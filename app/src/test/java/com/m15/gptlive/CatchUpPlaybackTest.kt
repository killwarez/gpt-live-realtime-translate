package com.m15.gptlive

import com.m15.gptlive.audio.InterpretationLag
import com.m15.gptlive.audio.LiveEdgeRecovery
import com.m15.gptlive.audio.catchUpSpeed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatchUpPlaybackTest {
    @Test fun recoveryPrecedesTenSecondsAndIgnoresShortSpikesAndSilence() {
        val recovery = LiveEdgeRecovery()
        assertFalse(recovery.shouldRestart(9_000, 9_000, true, 0))
        assertFalse(recovery.shouldRestart(9_200, 4_900, true, 0))
        assertFalse(recovery.shouldRestart(18_000, 9_000, true, 0))
        assertTrue(recovery.shouldRestart(18_400, 9_400, true, 0))
        assertFalse(recovery.shouldRestart(30_000, 20_000, false, 0))
        assertFalse(recovery.shouldRestart(31_000, 9_100, false, 9_100))
        assertTrue(recovery.shouldRestart(31_400, 9_500, false, 9_500))
    }

    @Test fun extraWordsInACompletedTranslationCannotSettleFutureSpeech() {
        val lag = InterpretationLag()
        lag.source("Tak", 0, 100)
        lag.translation("Да, конечно, согласен. ", 500, 900, 900)
        lag.estimate(1000, 900, 0)
        lag.source(" Potem", 5_000, 5_000)
        assertEquals(6_000L, lag.estimate(11_000, 900, 0))
    }
    @Test fun normalAtFiveSecondsAndFastWellBeforeTen() {
        assertEquals(1f, catchUpSpeed(5_000, 1f), 0f)
        assertEquals(1.25f, catchUpSpeed(5_001, 1f), 0f)
        assertEquals(1.5f, catchUpSpeed(8_000, 1.25f), 0f)
        assertEquals(1.5f, catchUpSpeed(7_500, 1.5f), 0f)
        assertEquals(1f, catchUpSpeed(4_500, 1.5f), 0f)
    }

    @Test fun listeningToEarlierSpeechIsVisibleEvenIfTheDeviceQueueIsEmpty() {
        val lag = InterpretationLag()
        lag.source("Первое предложение. ", 1_000, 2_000)
        lag.source("Второе предложение. ", 3_000, 4_000)
        lag.translation("First. ", 100, 200, 4_000)
        assertEquals(7_000L, lag.estimate(8_000, 0, 0))
        assertEquals(5_000L, lag.estimate(8_000, 200, 0))
        assertEquals(10_000L, lag.estimate(13_000, 200, 0))
    }

    @Test fun wordFragmentsAndCaptionsAheadOfPlaybackDoNotEraseDelay() {
        val lag = InterpretationLag()
        lag.source("Przy", 100, 300)
        lag.source("kład. ", 300, 500)
        lag.translation("При", 2_000, 2_400, 2_000)
        lag.translation("мер.", 2_400, 3_000, 2_200)
        assertEquals(5_900L, lag.estimate(6_000, 1_999, 100))
        assertEquals(350L, lag.estimate(6_000, 3_000, 350))
        assertEquals(0L, lag.estimate(86_000, 3_000, 0))
    }

    @Test fun tenMinuteMonologueTracksFourAndEightSecondDelaysIndependentlyOfPacketQueue() {
        val lag = InterpretationLag()
        for (second in 0 until 600) {
            val now = second * 1_000L
            lag.source("Текст доклада. ", now, now + 900)
            lag.translation("Lecture. ", now + 4_000, now + 4_900, now + 4_000)
            val extraDelay = if (second in 200..400) 4_000 else 0
            val estimate = lag.estimate(now, now - extraDelay, 0)
            if (second in 30..190 || second in 420..599) assertTrue(estimate in 3_000..5_000)
            if (second in 220..390) assertTrue(estimate in 7_000..9_000)
        }
    }
}
