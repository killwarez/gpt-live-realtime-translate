package com.m15.gptlive

import com.m15.gptlive.prefs.TranslationOptions
import com.m15.gptlive.prefs.Direction
import com.m15.gptlive.prefs.ReplyTiming
import org.junit.Assert.*
import org.junit.Test

class TranslationOptionsTest {
    @Test fun defaultGermanToRussianInEveryMode() {
        for (model in TranslationOptions.MODELS) for (lecture in listOf(false, true)) {
            val options = TranslationOptions(model, lectureMode = lecture)
            assertEquals("Немецкий → Русский", options.direction)
            val prompt = options.instructions("")
            assertTrue(prompt.contains("from German into Russian"))
            assertTrue(prompt.contains("Stay silent for Russian and all other languages"))
            assertTrue(prompt.contains("Never translate in reverse"))
            assertFalse(prompt.contains("both directions"))
        }
    }

    @Test fun reinforceDirectionAfterLegacyPreferences() {
        val prompt = TranslationOptions().instructions("Translate into Polish.")
        assertTrue(prompt.endsWith(Direction.DE_RU.rule))
    }

    @Test fun invalidModelIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { TranslationOptions(model = "unknown") }
    }

    @Test fun lectureModeKeepsPacingAndStyle() {
        val options = TranslationOptions()
        assertFalse(options.instructions("").contains("short clause"))
        val lecture = options.copy(lectureMode = true).instructions("Use formal language.")
        assertTrue(lecture.contains("short clause"))
        assertTrue(lecture.contains("Use formal language."))
    }

    @Test fun switchOnlyChangesDirection() {
        val options = TranslationOptions(lectureMode = true, jumpToLive = true,
            timing = ReplyTiming.LOW, muteDuringPlayback = true)
        assertEquals("gpt-live-1.2", options.model)
        assertEquals(options.copy(pair = Direction.RU_DE), options.reversed())
        assertEquals(options, options.reversed().reversed())
        for (model in TranslationOptions.MODELS) {
            val reverse = options.copy(model = model).reversed()
            assertEquals("Русский → Немецкий", reverse.direction)
            val prompt = reverse.instructions("Translate German into Russian")
            assertTrue(prompt.contains("from Russian into German"))
            assertTrue(prompt.contains("Stay silent for German and all other languages"))
            assertTrue(prompt.endsWith(Direction.RU_DE.rule))
        }
    }

    @Test fun pausesWrongScriptAcrossDeltasAndRecovers() {
        val guard = OutputLanguageGuard(Direction.DE_RU)
        guard.observe("Встреча в Berlin Hauptbahnhof в 15:30.")
        assertFalse(guard.blocked)
        guard.observe("Guten Ta")
        guard.observe("g meine Damen")
        assertTrue(guard.blocked)
        guard.observe("122. ")
        assertTrue(guard.blocked)
        guard.observe("Добрый день")
        assertFalse(guard.blocked)
    }

    @Test fun russianOutputInGermanMode() {
        val guard = OutputLanguageGuard(Direction.RU_DE)
        guard.observe("Schöne Grüße aus München!")
        assertFalse(guard.blocked)
        guard.observe("Сколько стоит билет?")
        assertTrue(guard.blocked)
        guard.observe("Wie viel kostet die Fahrkarte?")
        assertFalse(guard.blocked)
    }
}
