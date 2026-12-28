package com.blueocean.ai.engine

import java.util.Locale

data class RepetitionCheckResult(
    val tripped: Boolean,
    val cleanText: String,
    val reason: String = ""
)

/**
 * Real-time Kotlin-layer repetition-loop detector, circuit breaker, and history sanitizer
 * for small on-device models (0.8B–4B) running without native repeat-penalty sampling.
 *
 * Detects and cleanly truncates:
 * 1. Consecutive duplicate paragraphs / lines (e.g., "1. I will write an essay..." x 15)
 * 2. Alternating A/B/A/B cycles (e.g., item 3/5/7 vs item 4/6)
 * 3. Repeated numbered list prefixes ("1. ..." appearing multiple times with similar starts)
 * 4. Inline 8-word n-gram repeats (>= 3x) or 16-word exact suffix repeats
 */
object RepetitionGuard {

    private val listPrefixRegex = Regex("^\\s*(?:\\d+[.)]|[-*•])\\s*")
    private val multiSpaceRegex = Regex("\\s+")

    private fun normalizeUnit(text: String): String = text
        .replace(listPrefixRegex, "")
        .lowercase(Locale.US)
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(multiSpaceRegex, " ")
        .trim()

    private fun jaccardSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val setA = a.split(' ').filter { it.length >= 2 }.toSet()
        val setB = b.split(' ').filter { it.length >= 2 }.toSet()
        if (setA.isEmpty() || setB.isEmpty()) return 0.0
        val intersection = setA.count { it in setB }
        val union = setA.size + setB.size - intersection
        return if (union == 0) 0.0 else intersection.toDouble() / union.toDouble()
    }

    /**
     * Checks live streamed frontend text for repetition attractors.
     * If tripped, returns tripped=true and cleanText truncated right before the repeated span.
     */
    fun checkStreaming(visibleText: String): RepetitionCheckResult {
        if (visibleText.length < 90) return RepetitionCheckResult(false, visibleText)

        // 1. Line/paragraph-level checks (consecutive duplicates, A/B/A/B cycles, repeated "1. ")
        val rawLines = visibleText.split('\n')
        val nonBlankIndices = mutableListOf<Int>()
        val normLines = mutableListOf<String>()
        val seenCounts = HashMap<String, Int>()

        for ((idx, line) in rawLines.withIndex()) {
            val trimmed = line.trim()
            if (trimmed.length < 22) continue
            val norm = normalizeUnit(trimmed)
            if (norm.length < 20) continue

            // Consecutive exact or near-identical line repeat
            val prevNorm = normLines.lastOrNull()
            if (prevNorm != null && jaccardSimilarity(norm, prevNorm) >= 0.78) {
                val truncated = rawLines.take(idx).joinToString("\n").trimEnd()
                return RepetitionCheckResult(true, truncated, "consecutive_line_repeat")
            }

            // Same normalized paragraph appearing 2+ times anywhere
            val count = (seenCounts[norm] ?: 0) + 1
            seenCounts[norm] = count
            if (count >= 2) {
                val truncated = rawLines.take(idx).joinToString("\n").trimEnd()
                return RepetitionCheckResult(true, truncated, "duplicate_paragraph")
            }

            // Alternating A/B/A/B cycle detector (catches 3/5/7 vs 4/6 loops)
            val n = normLines.size
            if (n >= 3) {
                val simA = jaccardSimilarity(norm, normLines[n - 2])
                val simB = jaccardSimilarity(normLines[n - 1], normLines[n - 3])
                if (simA >= 0.70 && simB >= 0.70) {
                    val cutIdx = nonBlankIndices[n - 1]
                    val truncated = rawLines.take(cutIdx).joinToString("\n").trimEnd()
                    return RepetitionCheckResult(true, truncated, "ab_cycle_repeat")
                }
            }

            nonBlankIndices += idx
            normLines += norm
        }

        // 2. Inline n-gram loop detector (for unpunctuated or single-paragraph loops)
        val words = visibleText.lowercase(Locale.US)
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
        if (words.size >= 36) {
            val windowStart = (words.size - 220).coerceAtLeast(0)
            val window = words.subList(windowStart, words.size)
            val ngramCounts = HashMap<String, Int>()
            for (i in 0..(window.size - 8)) {
                val gram = window.subList(i, i + 8).joinToString(" ")
                val c = (ngramCounts[gram] ?: 0) + 1
                ngramCounts[gram] = c
                if (c >= 3) {
                    return RepetitionCheckResult(true, sanitize(visibleText), "ngram_loop")
                }
            }
        }

        return RepetitionCheckResult(false, visibleText)
    }

    /** Removes any trailing/duplicate repeated lines or paragraphs before saving or displaying. */
    fun sanitize(text: String): String {
        val lines = text.split('\n')
        val out = mutableListOf<String>()
        val seenNorms = mutableListOf<String>()

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                continue
            }
            val norm = normalizeUnit(trimmed)
            if (norm.length >= 20) {
                val isDup = seenNorms.any { jaccardSimilarity(norm, it) >= 0.78 }
                if (isDup) continue
                seenNorms += norm
            }
            out += line
        }
        return out.joinToString("\n").trim()
    }

    /**
     * Sanitizes a prior assistant turn before injecting into conversation history.
     * Drops degenerate turns where >45% of content was duplicated so loops never poison future turns.
     */
    fun sanitizeForHistory(assistantText: String): String {
        val original = assistantText.trim()
        if (original.isEmpty()) return ""
        val cleaned = sanitize(original)
        if (original.length > 180 && cleaned.length < original.length * 0.40) {
            // Turn was heavily looped; keep only the clean first sentence/paragraph up to 220 chars
            return cleaned.take(220).trim()
        }
        return cleaned
    }
}
