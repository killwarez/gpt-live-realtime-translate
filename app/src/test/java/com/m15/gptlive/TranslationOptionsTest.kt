package com.m15.gptlive

import com.m15.gptlive.prefs.TranslationOptions
import org.junit.Assert.*
import org.junit.Test

class TranslationOptionsTest {
    @Test fun onlyGermanToRussianInEveryMode() {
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
        assertTrue(prompt.endsWith("Only translate German speech into Russian."))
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
}
