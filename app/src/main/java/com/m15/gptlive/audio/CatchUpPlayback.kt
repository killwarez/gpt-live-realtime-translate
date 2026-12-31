package com.m15.gptlive.audio

internal const val TARGET_LAG_MS = 5_000L
internal const val CRITICAL_LAG_MS = 10_000L
internal const val CATCH_UP_SPEED = 1.5f

internal class LiveEdgeRecovery {
    private var nearLimitSince = -1L

    fun shouldRestart(nowMs: Long, translationMs: Long, activeSpeech: Boolean, queuedMs: Long): Boolean {
        if (translationMs < CRITICAL_LAG_MS - 1_000 || (!activeSpeech && queuedMs < TARGET_LAG_MS)) {
            nearLimitSince = -1
            return false
        }
        if (nearLimitSince < 0) nearLimitSince = nowMs
        return nowMs - nearLimitSince >= 400
    }
}

internal fun catchUpSpeed(lagMs: Long, currentSpeed: Float): Float = when {
    lagMs >= 8_000 -> CATCH_UP_SPEED
    lagMs > TARGET_LAG_MS -> if (currentSpeed == CATCH_UP_SPEED && lagMs > 7_000) currentSpeed else 1.25f
    lagMs > 4_500 && currentSpeed > 1f -> 1.25f
    else -> 1f
}

/** Times on the input clock are never compared directly with times on the output clock.
 * Align the two transcripts approximately, in order. A translated sentence end settles
 * the rest of its source sentence when the languages use different numbers of words. */
internal class InterpretationLag {
    private class TextStream {
        var inWord = false
        var atEnd = false

        fun scan(text: String, visit: (Int, Boolean) -> Unit) {
            text.forEachIndexed { i, c ->
                val ideograph = c in '\u3400'..'\u9fff' || c in '\u3040'..'\u30ff'
                if (c.isLetterOrDigit()) {
                    if (ideograph || !inWord) visit(i, false)
                    inWord = !ideograph
                    atEnd = false
                } else if (c !in "'’" && Character.getType(c) != Character.NON_SPACING_MARK.toInt()) {
                    inWord = false
                    if (c in ".!?。！？" && !atEnd) {
                        visit(i, true)
                        atEnd = true
                    }
                }
            }
        }
    }

    private data class Mark(val timeMs: Long, val end: Boolean, val capturedByMs: Long = Long.MAX_VALUE)
    private val input = ArrayDeque<Mark>()
    private val output = ArrayDeque<Mark>()
    private val source = TextStream()
    private val target = TextStream()
    private var lastInputMs = 0L
    private var lastOutputMs = 0L
    private var crossedBoundary = false
    private var waitingAtBoundaryMs = -1L
    var lastSourceArrivalMs = -1L
        private set
    var lastTranslationArrivalMs = -1L
        private set

    fun source(text: String, startMs: Long, endMs: Long, arrivedMs: Long = endMs) {
        lastSourceArrivalMs = arrivedMs
        source.scan(text) { index, end ->
            lastInputMs = maxOf(lastInputMs, interpolate(startMs, endMs, index, text.length))
            input.addLast(Mark(lastInputMs, end))
        }
    }

    fun translation(text: String, startMs: Long, endMs: Long, arrivedMs: Long) {
        lastTranslationArrivalMs = arrivedMs
        target.scan(text) { index, end ->
            lastOutputMs = maxOf(lastOutputMs, interpolate(startMs, endMs, index, text.length))
            output.addLast(Mark(lastOutputMs, end, arrivedMs))
        }
    }

    fun estimate(nowMs: Long, heardMs: Long, localQueueMs: Long): Long {
        while (output.isNotEmpty() && output.first().timeMs <= heardMs && input.isNotEmpty()) {
            val spoken = output.removeFirst()
            // Expanded wording in the target language cannot pay for future source speech.
            if (input.first().timeMs > spoken.capturedByMs) continue
            if (spoken.end) {
                if (!crossedBoundary || input.first().end) {
                    val boundary = input.indexOfFirst { it.end && it.timeMs <= spoken.capturedByMs }
                    if (boundary >= 0) repeat(boundary + 1) { input.removeFirst() }
                }
                crossedBoundary = false
                waitingAtBoundaryMs = -1L
            } else {
                if (input.first().end) {
                    if (waitingAtBoundaryMs < 0) waitingAtBoundaryMs = spoken.timeMs
                    // Allow extra words before the end of a longer rendering. Resume advancing
                    // if the model merges two sentences and omits the expected punctuation.
                    if (spoken.timeMs - waitingAtBoundaryMs < 2_000) continue
                }
                while (input.firstOrNull()?.end == true) {
                    input.removeFirst()
                    crossedBoundary = true
                }
                if (input.isNotEmpty() && input.first().timeMs <= spoken.capturedByMs) input.removeFirst()
                waitingAtBoundaryMs = -1L
            }
        }
        // Punctuation alone does not represent speech still waiting to be heard.
        val oldest = input.firstOrNull { !it.end }
        return maxOf(localQueueMs, oldest?.let { nowMs - it.timeMs } ?: 0L)
    }

    private fun interpolate(start: Long, end: Long, index: Int, length: Int) =
        start + (end - start).coerceAtLeast(0L) * index / length
}
