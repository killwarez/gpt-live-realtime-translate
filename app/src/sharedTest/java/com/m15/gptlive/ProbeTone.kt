package com.m15.gptlive

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** A quarter-second marker for the hardware probe. The detector retains spectral classes, not a recording. */
internal object ProbeTone {
    val frequencies = listOf(600, 1300, 900, 1600, 700)

    fun render(rate: Int, channels: Int): ShortArray {
        val frames = rate / 4
        return ShortArray(frames * channels) { sample ->
            val frame = sample / channels
            val part = frame * frequencies.size / frames
            val phase = frame.toDouble() / rate - part * 0.05
            // Keep 10 ms of quiet per slot and a short ramp on both ends of each tone.
            val envelope = min(1.0, min(phase, 0.04 - phase) / 0.004).coerceAtLeast(0.0)
            (700 * envelope * sin(2 * PI * frequencies[part] * phase)).toInt().toShort()
        }
    }
}

internal class ProbeToneDetector {
    private val frameSize = 240 // 10 ms of the actual 24 kHz mono stream delivered by DefaultAudioCapture
    private val coefficients = ProbeTone.frequencies.map { 2 * cos(2 * PI * it / 24000) }
    private val first = DoubleArray(coefficients.size)
    private val second = DoubleArray(coefficients.size)
    private val recent = IntArray(25) { -1 }
    private var next = 0
    private var windows = 0
    private var samples = 0
    private var energy = 0.0
    @Volatile var detected = false
        private set

    fun accept(pcm: ShortArray) {
        if (detected) return
        for (sample in pcm) {
            val value = sample.toDouble()
            energy += value * value
            for (i in coefficients.indices) {
                val result = value + coefficients[i] * first[i] - second[i]
                second[i] = first[i]
                first[i] = result
            }
            if (++samples == frameSize) {
                finishWindow()
                if (detected) return
            }
        }
    }

    private fun finishWindow() {
        var winner = -1
        var best = 0.0
        for (i in coefficients.indices) {
            val power = first[i] * first[i] + second[i] * second[i] - coefficients[i] * first[i] * second[i]
            if (power > best) { best = power; winner = i }
        }
        // At least half the window energy must belong to one marker frequency.
        recent[next] = if (energy > frameSize * 4 && 2 * best > 0.5 * frameSize * energy) winner else -1
        next = (next + 1) % recent.size
        if (++windows >= recent.size) {
            detected = coefficients.indices.all { slot ->
                (0 until 5).count { at -> recent[(next + slot * 5 + at) % recent.size] == slot } >= 2
            }
        }
        samples = 0
        energy = 0.0
        first.fill(0.0)
        second.fill(0.0)
    }
}
