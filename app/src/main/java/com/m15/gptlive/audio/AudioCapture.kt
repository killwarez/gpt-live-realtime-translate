package com.m15.gptlive.audio

import android.Manifest
import android.media.AudioRouting
import android.os.Handler
import android.os.Looper
import android.media.AudioRecord
import android.media.MicrophoneDirection
import android.os.Build
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import androidx.annotation.RequiresPermission

interface AudioCapture {
    fun start(onPcm: (ShortArray) -> Unit, onFailure: (String) -> Unit)
    fun stop()
}

/** Negotiates a device PCM format and delivers mono 24 kHz audio to the Live client. */
class DefaultAudioCapture(private val routes: AudioRoutes) : AudioCapture {
    private companion object { const val TAG = "AudioCapture" }

    @Volatile private var record: AudioRecord? = null
    internal val routedDevice get() = record?.routedDevice
    internal val silencedBySystem get() = if (Build.VERSION.SDK_INT >= 29)
        record?.activeRecordingConfiguration?.isClientSilenced else null

    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    override fun start(onPcm: (ShortArray) -> Unit, onFailure: (String) -> Unit) {
        stop()
        val rec = openRecorder(routes)
        record = rec
        val owner = routes.generation
        val direction = routes.state.value.direction
        val rejectedDirection = if (Build.VERSION.SDK_INT >= 29 &&
            routes.inputDevice?.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC && direction != MicDirection.AUTO) {
            val request = if (direction == MicDirection.FRONT) MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER
                else MicrophoneDirection.MIC_DIRECTION_AWAY_FROM_USER
            !runCatching { rec.setPreferredMicrophoneDirection(request) }.getOrDefault(false)
        } else false
        fun report() {
            if (record !== rec) return
            val names = if (Build.VERSION.SDK_INT >= 28)
                runCatching { rec.activeMicrophones.map { it.description }.distinct().joinToString(", ") }.getOrNull()
            else null
            val detail = listOfNotNull(names?.takeIf { it.isNotBlank() },
                "Направление не поддержано".takeIf { rejectedDirection }).joinToString(" · ").ifEmpty { null }
            routes.report(true, rec.routedDevice, owner, detail)
        }
        rec.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { report() }, Handler(Looper.getMainLooper()))
        attachEffects(rec.audioSessionId)
        report()
        running = true
        thread = Thread({
            try {
                captureLoop(rec, onPcm)
            } catch (e: Exception) {
                if (running && record === rec) onFailure(e.message ?: "Микрофон отключён")
            }
        }, "gptlive-capture").apply {
            isDaemon = true
            start()
        }
    }

    /** Enable platform AEC/NS on the record session when the device offers them. */
    private fun attachEffects(sessionId: Int) {
        if (AcousticEchoCanceler.isAvailable()) {
            aec = try {
                AcousticEchoCanceler.create(sessionId)?.also { it.enabled = true }
            } catch (t: Throwable) { Log.w(TAG, "AEC create failed: ${t.message}"); null }
        } else {
            Log.w(TAG, "AcousticEchoCanceler not available on this device")
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = try {
                NoiseSuppressor.create(sessionId)?.also { it.enabled = true }
            } catch (t: Throwable) { Log.w(TAG, "NS create failed: ${t.message}"); null }
        }
    }

    private fun captureLoop(rec: AudioRecord, onPcm: (ShortArray) -> Unit) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val channels = rec.channelCount
        val resampler = PcmResampler(rec.sampleRate, LIVE_RATE)
        val frame = ShortArray(maxOf(1, rec.sampleRate / 50) * channels)
        while (running && record === rec) {
            val n = rec.read(frame, 0, frame.size) // blocking
            when {
                n > 0 -> {
                    val output = resampler.convert(downmix(frame, n, channels))
                    if (output.isNotEmpty()) onPcm(output)
                }
                n < 0 -> {
                    Log.w(TAG, "AudioRecord read error: $n")
                    if (running) error("Ошибка чтения микрофона ($n)") else break
                }
            }
        }
    }

    override fun stop() {
        running = false
        val rec = record
        // stop() unblocks a pending read(); join before release so the loop never touches a dead object.
        try { rec?.stop() } catch (_: Throwable) {}
        thread?.let { t -> try { t.join(500) } catch (_: InterruptedException) {} }
        thread = null
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        aec = null
        ns = null
        try { rec?.release() } catch (_: Throwable) {}
        record = null
    }
}
