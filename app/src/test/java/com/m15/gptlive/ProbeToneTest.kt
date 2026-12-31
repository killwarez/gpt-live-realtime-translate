package com.m15.gptlive

import com.m15.gptlive.audio.PcmResampler
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ProbeToneTest {
    @Test fun hearsMarkerAtDeviceRatesThroughDelayAttenuationAndNoise() {
        for (rate in listOf(8000, 16000, 24000, 44100, 48000)) {
            val random = Random(rate)
            val emitted = ProbeTone.render(rate, 2)
            assertEquals(rate / 4 * 2, emitted.size)
            val mono = ShortArray(emitted.size / 2) { i ->
                assertEquals(emitted[2*i], emitted[2*i+1])
                (emitted[2*i] / 8 + random.nextInt(-15, 16)).toShort()
            }
            val microphone = ShortArray(1739) + PcmResampler(rate, 24000).convert(mono) + ShortArray(960)
            val detector = ProbeToneDetector()
            microphone.asList().chunked(113).forEach { detector.accept(it.toShortArray()) }
            assertTrue("marker at $rate Hz", detector.detected)
        }
    }

    @Test fun rejectsSilenceAmbientNoiseAndSingleOrReorderedTones() {
        val random = Random(872)
        val correct = ProbeTone.render(24000, 1)
        val reversedSlots = correct.asList().chunked(1200).reversed().flatten().toShortArray()
        val singleTone = ShortArray(24000) { (1000 * sin(2*PI*600*it/24000)).toInt().toShort() }
        for (unrelated in listOf(ShortArray(12000), ShortArray(24000) { random.nextInt(-700,701).toShort() },
                singleTone, reversedSlots, correct.copyOf(4700))) {
            val detector = ProbeToneDetector()
            detector.accept(unrelated)
            detector.accept(ShortArray(2400))
            assertFalse(detector.detected)
        }
    }
}
