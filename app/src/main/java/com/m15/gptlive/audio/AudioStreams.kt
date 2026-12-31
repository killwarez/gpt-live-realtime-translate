package com.m15.gptlive.audio

import android.Manifest
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresPermission

internal data class ChannelLayout(val count: Int, val indexMask: Int = 0)
internal fun layouts(counts: IntArray, masks: IntArray): List<ChannelLayout> {
    val indexed = masks.filter { it != 0 }.map { ChannelLayout(Integer.bitCount(it), it) }
    val inferred = counts.filter { it in 3..32 }.map {
        ChannelLayout(it, if (it == 32) -1 else (1 shl it) - 1)
    }
    val standard = listOf(ChannelLayout(1), ChannelLayout(2))
    val native = (standard.filter { it.count in counts } + indexed + inferred).sortedBy { it.count }
    return (native + standard).distinct()
}

internal fun <T> openFormat(rates: List<Int>, channels: List<ChannelLayout>, open: (Int, ChannelLayout) -> T): T {
    var last: RuntimeException? = null
    for (layout in channels) for (rate in rates) {
        try { return open(rate, layout) }
        catch (e: UnsupportedOperationException) { last = e }
        catch (e: IllegalArgumentException) { last = e }
        catch (e: IllegalStateException) { last = e }
    }
    throw IllegalStateException("Android не открыл аудиопоток PCM16 для выбранного устройства", last)
}

private fun format(rate: Int, channels: ChannelLayout, input: Boolean): AudioFormat {
    val builder = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    if (channels.indexMask != 0) builder.setChannelIndexMask(channels.indexMask)
    else builder.setChannelMask(if (input) {
        if (channels.count == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
    } else {
        if (channels.count == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
    })
    return builder.build()
}

private fun channelOptions(device: AudioDeviceInfo?, type: Int?): List<ChannelLayout> =
    if (Build.VERSION.SDK_INT < 31 && type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) listOf(ChannelLayout(1))
    else layouts(device?.channelCounts ?: intArrayOf(), device?.channelIndexMasks ?: intArrayOf())

private class RejectedDevice(message: String) : RuntimeException(message)

@RequiresPermission(Manifest.permission.RECORD_AUDIO)
internal fun openRecorder(routes: AudioRoutes): AudioRecord {
    val selected = routes.inputDevice
    val state = routes.state.value
    val rates = sampleRates(state.effectiveInputType, Build.VERSION.SDK_INT < 31, true, selected?.sampleRates ?: intArrayOf())
    return openFormat(rates, channelOptions(selected, state.effectiveInputType)) { rate, layout ->
        val audioFormat = format(rate, layout, true)
        val min = AudioRecord.getMinBufferSize(rate, audioFormat.channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder().setAudioFormat(audioFormat)
            .setAudioSource(captureSource(state.effectiveInputType, state.effectiveOutputType))
            .setBufferSizeInBytes(maxOf(min * 2, rate * layout.count * 2 / 5)).build()
        try {
            check(rec.state == AudioRecord.STATE_INITIALIZED)
            if (selected != null && !rec.setPreferredDevice(selected)) throw RejectedDevice("Android отклонил выбор микрофона")
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            rec
        } catch (e: Exception) { rec.release(); throw e }
    }
}

internal fun playbackAttributes(routes: AudioRoutes) = AudioAttributes.Builder()
    .setUsage(playbackUsage(routes.state.value.effectiveOutputType))
    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

internal fun openPlayback(routes: AudioRoutes, bufferMillis: Int, maxSpeed: Float = 1f): AudioTrack {
    val generation = routes.generation
    val selected = routes.outputDevice
    val type = routes.state.value.effectiveOutputType
    val rates = sampleRates(type, Build.VERSION.SDK_INT < 31, false, selected?.sampleRates ?: intArrayOf())
    return openFormat(rates, channelOptions(selected, type)) { rate, layout ->
        val audioFormat = format(rate, layout, false)
        val min = AudioTrack.getMinBufferSize(rate, audioFormat.channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder().setAudioAttributes(playbackAttributes(routes)).setAudioFormat(audioFormat)
            .setBufferSizeInBytes(maxOf(kotlin.math.ceil(min * maxSpeed.toDouble()).toInt(),
                (rate.toLong() * 2 * layout.count * bufferMillis / 1000).toInt()))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED)
            if (selected != null && !track.setPreferredDevice(selected)) throw RejectedDevice("Android отклонил устройство вывода")
            track.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener {
                routes.report(false, track.routedDevice, generation)
            }, Handler(Looper.getMainLooper()))
            track
        } catch (e: Exception) { track.release(); throw e }
    }
}
