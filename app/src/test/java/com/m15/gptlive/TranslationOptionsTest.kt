package com.m15.gptlive

import com.m15.gptlive.prefs.Language
import com.m15.gptlive.prefs.TranslationOptions
import org.junit.Assert.*
import org.junit.Test

class TranslationOptionsTest {
    @Test fun choosingTheOtherLanguageSwapsBothSides() {
        val original = TranslationOptions()
        assertEquals(TranslationOptions(Language.PL, Language.RU), original.withFirst(Language.PL))
        assertEquals(TranslationOptions(Language.PL, Language.RU), original.withSecond(Language.RU))
        assertEquals(Language.RU, original.withSecond(Language.EN).first)
    }

    @Test fun generatedInstructionsUseOnlyTheSelectedPair() {
        val prompt = TranslationOptions(Language.EN, Language.UK).instructions("Keep abbreviations.")
        assertTrue(prompt.contains("English and Ukrainian"))
        assertTrue(prompt.contains("both directions"))
        assertTrue(prompt.endsWith("Keep abbreviations."))
        assertFalse(prompt.contains("Polish"))
    }

    @Test fun invalidModelAndDuplicateLanguagesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { TranslationOptions(model = "unknown") }
        assertThrows(IllegalArgumentException::class.java) { TranslationOptions(Language.RU, Language.RU) }
    }

    @Test fun lectureModeAddsPacingAlongsideTheUsersPreferences() {
        val options = TranslationOptions()
        assertFalse(options.instructions("").contains("short clause"))
        val lecture = options.copy(lectureMode = true).instructions("Use formal language.")
        assertTrue(lecture.contains("short clause"))
        assertTrue(lecture.contains("Russian and Polish"))
        assertTrue(lecture.endsWith("Use formal language."))
    }
}
