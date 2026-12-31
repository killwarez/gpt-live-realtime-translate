package com.m15.gptlive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.m15.gptlive.audio.*
import kotlinx.coroutines.*
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Physical device test: short, low-level tones at the existing system volume; no network or recorded files. */
@RunWith(AndroidJUnit4::class)
class PhysicalAudioTest {
    @Test fun probeAttachedMicrophonesAndOutputs() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val fd = instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.RECORD_AUDIO")
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        }
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        ActivityScenario.launch(MainActivity::class.java).use {
            val failures = runBlocking(Dispatchers.Main) {
                val manager = context.getSystemService(AudioManager::class.java)
                // A separate preference file keeps the user's selected routes intact.
                val routes = AudioRoutes(context, manager, prefs = context.getSharedPreferences("physical_audio_probe", Context.MODE_PRIVATE))
                try {
                    val inventory = routes.state.value
                    val failures = mutableListOf<String>()
                    if (inventory.inputs.isEmpty() || inventory.outputs.isEmpty()) failures += "Empty audio inventory"
                    for (input in listOf(null) + inventory.inputs) for (output in listOf(null) + inventory.outputs) {
                        val pair = "${input?.label ?: "Авто"} → ${output?.label ?: "Авто"}"
                        try {
                            routes.choose(true, input?.key.orEmpty())
                            routes.choose(false, output?.key.orEmpty())
                            check(routes.state.value.input == input?.key.orEmpty() && routes.state.value.output == output?.key.orEmpty())
                            val reading = withTimeout(38_000) { probe(routes, manager) }
                            val result = "$pair | $reading"
                            Log.i("PhysicalAudioTest", result)
                            instrumentation.sendStatus(2, Bundle().apply { putString("audio_route", result) })
                            if (reading.problems.isNotEmpty()) failures += result
                        } catch (e: Exception) {
                            if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                            failures += "$pair | ${e.message ?: e.javaClass.simpleName}"
                            Log.w("PhysicalAudioTest", failures.last())
                        }
                    }
                    failures
                } finally { routes.dispose(); context.deleteSharedPreferences("physical_audio_probe") }
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        }
    }

    @android.annotation.SuppressLint("MissingPermission") // granted and checked before launching the activity
    private suspend fun probe(routes: AudioRoutes, manager: AudioManager): ProbeReading = coroutineScope {
        val detector = ProbeToneDetector()
        val samples = CompletableDeferred<Int>()
        val minimum = AtomicInteger(Int.MAX_VALUE)
        val maximum = AtomicInteger(Int.MIN_VALUE)
        val capture = DefaultAudioCapture(routes)
        val owner = coroutineContext.job
        var output: AudioTrack? = null
        try {
            routes.begin { owner.cancel(CancellationException("Device disconnected")) }
            capture.start({ pcm ->
                if (pcm.isNotEmpty()) {
                    detector.accept(pcm)
                    minimum.accumulateAndGet(pcm.min().toInt(), ::minOf)
                    maximum.accumulateAndGet(pcm.max().toInt(), ::maxOf)
                    samples.complete(pcm.size)
                }
            },
                { owner.cancel(CancellationException(it)) })
            val track = openPlayback(routes, 400)
            output = track
            val channels = track.channelCount
            val frames = track.sampleRate / 4
            val tone = ProbeTone.render(track.sampleRate, channels)
            track.play()
            withTimeout(3500) {
                var pos = 0
                while (pos < tone.size) {
                    val n = track.write(tone, pos, tone.size - pos, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0) { "AudioTrack.write $n" }
                    pos += n
                    if (n == 0) delay(10)
                }
                samples.await()
                while (track.playbackHeadPosition < frames || track.routedDevice == null ||
                    capture.routedDevice == null) delay(10)
            }
            // Noise gating can keep a quiet room silent. Allow more input time and report it separately.
            withTimeoutOrNull(1200) { while (!detector.detected) delay(20) }
            val state = routes.state.value
            val inputDevice = checkNotNull(capture.routedDevice) { "Android no longer reports the microphone port" }
            val outputDevice = checkNotNull(track.routedDevice) { "Android no longer reports the playback port" }
            val stream = track.audioAttributes.volumeControlStream
            ProbeReading(
                input = observedPort(state.input, state.selectedInput, inputDevice),
                output = observedPort(state.output, state.selectedOutput, outputDevice),
                inputMin = minimum.get(), inputMax = maximum.get(),
                systemSilenced = capture.silencedBySystem == true,
                outputMuted = manager.isStreamMute(stream), volume = manager.getStreamVolume(stream),
                playedFrames = track.playbackHeadPosition, sampleRate = track.sampleRate, markerDetected = detector.detected,
            )
        } finally {
            try { output?.release() } finally {
                try { capture.stop() } finally { routes.end() }
            }
        }
    }

    private fun observedPort(key: String, selected: AudioPort?, actual: AudioDeviceInfo): ProbePort {
        return ProbePort(key.isNotEmpty(), selected?.preferredId, actual.id, actual.type)
    }

}
