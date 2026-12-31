package com.m15.gptlive

import com.m15.gptlive.prefs.Direction

/** A script mismatch is a warning, not full language identification. Allow names and abbreviations. */
internal class OutputLanguageGuard(private val pair: Direction) {
    private var unexpected = 0
    private var expected = 0
    private var words = 0
    private var inWord = false
    var blocked = false
        private set

    fun observe(text: String) {
        for (c in text) {
            val latin = c in 'a'..'z' || c in 'A'..'Z' || c in "äöüÄÖÜßẞ"
            val russian = c in 'а'..'я' || c in 'А'..'Я' || c == 'ё' || c == 'Ё'
            if (!latin && !russian) {
                inWord = false
                continue
            }
            if (russian == (pair == Direction.DE_RU)) {
                unexpected = 0
                words = 0
                inWord = false
                if (++expected >= 3) blocked = false
            } else {
                expected = 0
                if (!inWord) words++
                inWord = true
                if (++unexpected >= 12 && words >= 3) blocked = true
            }
        }
    }
}
