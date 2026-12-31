package com.m15.gptlive

import org.junit.Assert.*
import org.junit.Test

class ProbeReadingTest {
    private val reading = ProbeReading(ProbePort(true, 4, 4, 15), ProbePort(true, 8, 8, 2),
        -400, 320, false, false, 4, 12000, 48000, false)

    @Test fun requiresVariationAndAudibleVolumeSettings() {
        assertTrue(reading.problems.isEmpty())
        for (constant in listOf(0, 1200, -32768)) {
            assertFalse(reading.copy(inputMin = constant, inputMax = constant).problems.isEmpty())
        }
        assertFalse(reading.copy(systemSilenced = true).problems.isEmpty())
        assertFalse(reading.copy(volume = 0).problems.isEmpty())
        assertFalse(reading.copy(outputMuted = true).problems.isEmpty())
        assertFalse(reading.copy(playedFrames = 11999).problems.isEmpty())
    }

    @Test fun checksEachExplicitPortAgainstItsIndependentNativeObservation() {
        assertTrue(reading.copy(input = ProbePort(false, null, 23, 15)).problems.isEmpty())
        assertFalse(reading.copy(input = ProbePort(true, null, 23, 15)).problems.isEmpty())
        val wrong = reading.copy(input = ProbePort(true, 4, 22, 15), output = ProbePort(true, 8, 19, 2))
        assertEquals(2, wrong.problems.size)
        assertTrue(wrong.toString().contains("#22"))
        assertTrue(wrong.toString().contains("#19"))
    }
}
