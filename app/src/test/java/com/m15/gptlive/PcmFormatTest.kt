package com.m15.gptlive

import android.media.AudioDeviceInfo.*
import com.m15.gptlive.audio.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class PcmFormatTest {
    @Test fun oneSecondOfAudioKeepsItsDurationAndPitchInBothDirections() {
        for (native in listOf(8000, 16000, 22050, 24000, 32000, 44100, 48000, 96000, 192000)) {
            for ((from, to) in listOf(native to LIVE_RATE, LIVE_RATE to native)) {
                val s = ShortArray(from) { (10000 * sin(2 * PI * 440 * it / from)).toInt().toShort() }
                val converted = PcmResampler(from, to).convert(s)
                assertEquals("$from -> $to", to, converted.size)
                // Measure the steady-state signal after the short FIR startup transient.
                val start = to / 10
                val end = start + to / 2
                val zeroCrossings = (start + 1 until end).count { converted[it - 1] <= 0 && converted[it] > 0 }
                assertTrue("$from -> $to produced $zeroCrossings cycles in 0.5 s", zeroCrossings in 219..221)
                var cosine = 0.0
                var sine = 0.0
                for (i in start until end) {
                    val angle = 2 * PI * 440 * i / to
                    cosine += converted[i] * cos(angle)
                    sine += converted[i] * sin(angle)
                }
                val amplitude = 2 * hypot(cosine, sine) / (end - start)
                assertTrue("$from -> $to amplitude $amplitude", amplitude in 9900.0..10100.0)
            }
        }
    }

    @Test fun streamingChunksAndOddBytePacketsGiveIdenticalAudio() {
        val native = ShortArray(44137) { (it * 73 - 2000).toShort() }
        val converter = PcmResampler(44100, LIVE_RATE)
        val actual = native.toList().chunked(137).flatMap { converter.convert(it.toShortArray()).asIterable() }.toShortArray()
        assertArrayEquals(PcmResampler(44100, LIVE_RATE).convert(native), actual)
        val pcm = ByteArray(16000) { (it * 17).toByte() }
        for (rate in listOf(8000, 24000, 44100)) {
            val stream = PlaybackPcm(rate)
            val split = pcm.toList().chunked(37).flatMap { stream.convert(it.toByteArray()).asIterable() }.toByteArray()
            assertArrayEquals(PlaybackPcm(rate).convert(pcm), split)
        }
    }

    @Test fun downsamplingRejectsOutOfBandAudioAndPreservesFullScaleDc() {
        val tone = ShortArray(48000) { (20000 * sin(2 * PI * 16500 * it / 48000)).toInt().toShort() }
        val output = PcmResampler(48000, 24000).convert(tone)
        val rms = sqrt(output.drop(128).map { it.toDouble() * it }.average())
        assertTrue("Aliased energy $rms", rms < 90)
        val dc = PcmResampler(8000, 24000).convert(ShortArray(160) { Short.MAX_VALUE })
        assertTrue(dc.all { it >= 32766 })
    }

    @Test fun legacyCallRatesAreIndependentAndPcmChannelsStayAligned() {
        assertEquals(listOf(8000), sampleRates(TYPE_BLUETOOTH_SCO, true, true, intArrayOf(44100)))
        assertEquals(listOf(16000, 8000), sampleRates(TYPE_BLUETOOTH_SCO, true, false, intArrayOf()))
        assertEquals(LIVE_RATE, sampleRates(TYPE_BUILTIN_SPEAKER, true, false, intArrayOf()).first())
        assertEquals(96000, sampleRates(TYPE_USB_DEVICE, false, true, intArrayOf(96000)).first())
        assertEquals(48000, sampleRates(TYPE_USB_DEVICE, false, false, intArrayOf(192000, 48000)).first())
        assertEquals(384000, sampleRates(TYPE_USB_DEVICE, false, true, intArrayOf(384000)).first())
        assertEquals(ChannelLayout(2), layouts(intArrayOf(2), intArrayOf()).first())
        val input = shortArrayOf(3000, 1000, -1000, -3000, 32767, -32768, 0, 1)
        assertArrayEquals(shortArrayOf(0, 0), downmix(input, 8, 4))
        assertArrayEquals(shortArrayOf(2000, -2000), downmix(input, 4, 2))
        assertArrayEquals(byteArrayOf(1, 2, 1, 2, 3, 4, 3, 4), interleaveMono(byteArrayOf(1, 2, 3, 4, 5, 6), 4, 2))
    }

    @Test fun negotiatesUnsupportedRatesAndMultichannelLayoutsWithoutSwallowingPermissionDenial() {
        val options = layouts(intArrayOf(1, 6), intArrayOf(63, 63))
        assertEquals(listOf(ChannelLayout(1), ChannelLayout(6, 63), ChannelLayout(2)), options)
        val result = openFormat(listOf(24000, 48000), options) { rate, layout ->
            if (rate != 48000 || layout.count != 6) throw UnsupportedOperationException()
            rate to layout.count
        }
        assertEquals(48000 to 6, result)
        assertThrows(SecurityException::class.java) { openFormat(listOf(8000), options) { _, _ -> throw SecurityException() } }
        assertThrows(IllegalStateException::class.java) { openFormat(listOf(8000), options) { _, _ -> throw IllegalArgumentException() } }
    }
}
