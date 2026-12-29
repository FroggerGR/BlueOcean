package com.blueocean.ai.voice

import kotlin.math.roundToLong
import kotlin.random.Random

enum class PauseBoundaryType {
    CONTINUATION,
    STANDARD,
    QUESTION,
    EXCLAMATION,
    LIST_ITEM,
    PARAGRAPH_BREAK
}

/**
 * Pure, deterministic/testable inter-sentence pause calculator.
 * Hard guarantee: every returned value is strictly within [MIN_PAUSE_MS, MAX_PAUSE_MS] (200ms..900ms),
 * biased toward the brisker lower end with subtle organic variation.
 */
class DynamicPausePolicy(
    private val random: Random = Random.Default
) {
    companion object {
        const val MIN_PAUSE_MS = 200L
        const val MAX_PAUSE_MS = 900L

        private val CONTINUATION_STARTERS = listOf(
            "and ", "but ", "so ", "because ", "which ", "then ", "plus ", "also ", "though "
        )
    }

    fun classify(
        completedSentence: String,
        nextSentence: String? = null,
        isParagraphBreak: Boolean = false
    ): PauseBoundaryType {
        if (isParagraphBreak) return PauseBoundaryType.PARAGRAPH_BREAK
        val cur = completedSentence.trim()
        if (cur.isEmpty()) return PauseBoundaryType.CONTINUATION

        val strippedEnd = cur.trimEnd('"', '\'', ')', ']')
        val lastChar = strippedEnd.lastOrNull() ?: '.'

        if (lastChar == '?') return PauseBoundaryType.QUESTION
        if (lastChar == '!') return PauseBoundaryType.EXCLAMATION

        val nextLower = nextSentence?.trimStart()?.lowercase().orEmpty()
        if (nextLower.isNotEmpty() && CONTINUATION_STARTERS.any { nextLower.startsWith(it) }) {
            return PauseBoundaryType.CONTINUATION
        }

        val wordCount = cur.split(Regex("\\s+")).count { it.isNotBlank() }
        if (wordCount <= 4) return PauseBoundaryType.CONTINUATION

        val nextTrimmed = nextSentence?.trimStart().orEmpty()
        if (nextTrimmed.startsWith("first", ignoreCase = true) ||
            nextTrimmed.startsWith("second", ignoreCase = true) ||
            nextTrimmed.startsWith("third", ignoreCase = true) ||
            nextTrimmed.startsWith("next", ignoreCase = true) ||
            nextTrimmed.startsWith("finally", ignoreCase = true)
        ) {
            return PauseBoundaryType.LIST_ITEM
        }

        return PauseBoundaryType.STANDARD
    }

    fun nextPauseMs(
        completedSentence: String,
        nextSentence: String? = null,
        isParagraphBreak: Boolean = false
    ): Long {
        val type = classify(completedSentence, nextSentence, isParagraphBreak)
        val (low, high) = when (type) {
            PauseBoundaryType.CONTINUATION -> 220L to 410L
            PauseBoundaryType.STANDARD -> 320L to 540L
            PauseBoundaryType.EXCLAMATION -> 280L to 470L
            PauseBoundaryType.QUESTION -> 420L to 620L
            PauseBoundaryType.LIST_ITEM -> 340L to 520L
            PauseBoundaryType.PARAGRAPH_BREAK -> 620L to 900L
        }
        val u = random.nextDouble()
        val skewed = Math.pow(u, 1.45)
        val base = low + ((high - low) * skewed)
        val jitter = (random.nextDouble() * 44.0) - 22.0
        return (base + jitter).roundToLong().coerceIn(MIN_PAUSE_MS, MAX_PAUSE_MS)
    }
}
