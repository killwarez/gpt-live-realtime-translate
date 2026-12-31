package com.m15.gptlive.audio

import android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
import kotlin.math.*

internal const val LIVE_RATE = 24_000

internal fun sampleRates(type: Int?, legacy: Boolean, input: Boolean, advertised: IntArray): List<Int> {
    if (legacy && type == TYPE_BLUETOOTH_SCO) return if (input) listOf(8000) else listOf(16000, 8000)
    val native = advertised.filter { it > 0 }.distinct().sorted()
    val usual = if (type == TYPE_BLUETOOTH_SCO) listOf(16000, 32000, 8000, LIVE_RATE, 48000, 44100)
        else listOf(LIVE_RATE, 48000, 44100, 32000, 16000, 8000)
    return (usual.filter { it in native } + native + usual).distinct()
}

/** Causal, windowed-sinc PCM16 converter. Integer phase survives partial reads without clock drift. */
internal class PcmResampler(private val from: Int, private val to: Int) {
    init { require(from > 0 && to > 0) }
    private val cutoff = min(1.0, to.toDouble() / from) * 0.94
    private val radius = ceil(12 / cutoff).toInt()
    private val history = ShortArray(radius * 2 + 2)
    private val filters = if (from == to) emptyArray() else Array(128) { phase ->
        val delay = radius + phase / 128.0
        val taps = DoubleArray(history.size) { k ->
            val x = k - delay
            if (abs(x) >= radius) 0.0 else {
                val sinc = if (abs(x) < 1e-12) cutoff else sin(PI * cutoff * x) / (PI * x)
                sinc * (0.42 + 0.5 * cos(PI * x / radius) + 0.08 * cos(2 * PI * x / radius))
            }
        }
        val sum = taps.sum()
        FloatArray(taps.size) { (taps[it] / sum).toFloat() }
    }
    private var cursor = 0
    private var remainder = 0
    private var first = true

    fun convert(samples: ShortArray, length: Int = samples.size): ShortArray {
        require(length in 0..samples.size)
        if (from == to) return if (length == samples.size) samples else samples.copyOf(length)
        val output = ShortArray(((remainder + length.toLong() * to) / from).toInt())
        var pos = 0
        for (i in 0 until length) {
            val sample = samples[i]
            if (first) { history.fill(sample); first = false }
            history[cursor] = sample
            remainder += to
            while (remainder >= from) {
                remainder -= from
                val taps = filters[(remainder.toLong() * filters.size / to).toInt()]
                var index = cursor
                var value = 0f
                for (tap in taps) {
                    value += tap * history[index]
                    if (--index < 0) index = history.lastIndex
                }
                output[pos++] = value.roundToInt().coerceIn(-32768, 32767).toShort()
            }
            if (++cursor == history.size) cursor = 0
        }
        return output
    }
}

internal fun downmix(samples: ShortArray, count: Int, channels: Int): ShortArray {
    require(channels > 0 && count in 0..samples.size && count % channels == 0)
    if (channels == 1) return if (count == samples.size) samples else samples.copyOf(count)
    return ShortArray(count / channels) { frame ->
        var sum = 0
        for (c in 0 until channels) sum += samples[frame * channels + c]
        (sum / channels).toShort()
    }
}

/** Converts the wire stream into native-rate mono PCM before playback buffering. */
internal class PlaybackPcm(rate: Int) {
    private val converter = PcmResampler(LIVE_RATE, rate)
    private val passthrough = rate == LIVE_RATE
    private var lowByte = -1

    fun convert(bytes: ByteArray): ByteArray {
        if (lowByte < 0 && bytes.size % 2 == 0 && passthrough) return bytes
        val samples = ShortArray((bytes.size + if (lowByte >= 0) 1 else 0) / 2)
        var index = 0
        for (byte in bytes) {
            if (lowByte < 0) lowByte = byte.toInt() and 255 else {
                samples[index++] = (lowByte or (byte.toInt() shl 8)).toShort()
                lowByte = -1
            }
        }
        val output = converter.convert(samples)
        return ByteArray(output.size * 2).also { encoded ->
            output.forEachIndexed { i, sample ->
                encoded[2*i] = sample.toByte()
                encoded[2*i+1] = (sample.toInt() shr 8).toByte()
            }
        }
    }
}

internal fun interleaveMono(bytes: ByteArray, length: Int, channels: Int): ByteArray {
    if (channels == 1) return bytes
    val result = ByteArray(length * channels)
    var dest = 0
    for (i in 0 until length step 2) repeat(channels) {
        result[dest++] = bytes[i]
        result[dest++] = bytes[i + 1]
    }
    return result
}
