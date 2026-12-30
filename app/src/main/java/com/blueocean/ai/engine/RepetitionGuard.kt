package com.blueocean.ai.engine

import java.util.Locale

data class RepetitionCheckResult(
    val tripped: Boolean,
    val cleanText: String,
    val reason: String = ""
)

/**
 * Real-time Kotlin-layer repetition-loop detector, circuit breaker, and history sanitizer
 * for small on-device models (1.7B-9B), with Unicode support and fenced-code protection.
 */
object RepetitionGuard {

    private val listPrefixRegex = Regex("^\\s*(?:\\d+[.)]|[-*•])\\s*")
    private val multiSpaceRegex = Regex("\\s+")
    private val nonWordUnicodeRegex = Regex("[^\\p{L}\\p{N}\\s]")

    private fun normalizeUnit(text: String): String = text
        .replace(listPrefixRegex, "")
        .lowercase(Locale.ROOT)
        .replace(nonWordUnicodeRegex, " ")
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
     * Skips fenced code blocks so legitimate repeated boilerplate/HTML/CSS lines don't false-trip.
     */
    fun checkStreaming(visibleText: String): RepetitionCheckResult {
        if (visibleText.length < 90) return RepetitionCheckResult(false, visibleText)

        val rawLines = visibleText.split('\n')
        val nonBlankIndices = mutableListOf<Int>()
        val normLines = mutableListOf<String>()
        val seenCounts = HashMap<String, Int>()
        var inCodeFence = false

        for ((idx, line) in rawLines.withIndex()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (inCodeFence || trimmed.length < 22) continue
            val norm = normalizeUnit(trimmed)
            if (norm.length < 20) continue

            val prevNorm = normLines.lastOrNull()
            if (prevNorm != null && jaccardSimilarity(norm, prevNorm) >= 0.90) {
                val truncated = rawLines.take(idx).joinToString("\n").trimEnd()
                return RepetitionCheckResult(true, truncated, "consecutive_line_repeat")
            }

            val count = (seenCounts[norm] ?: 0) + 1
            seenCounts[norm] = count
            if (count >= 2) {
                val truncated = rawLines.take(idx).joinToString("\n").trimEnd()
                return RepetitionCheckResult(true, truncated, "duplicate_paragraph")
            }

            val n = normLines.size
            if (n >= 3) {
                val simA = jaccardSimilarity(norm, normLines[n - 2])
                val simB = jaccardSimilarity(norm, normLines[n - 1])
                val simPrev = jaccardSimilarity(normLines[n - 1], normLines[n - 3])
                if (simA >= 0.88 && simPrev >= 0.88 && simB < 0.90) {
                    val cutIdx = nonBlankIndices[n - 1]
                    val truncated = rawLines.take(cutIdx).joinToString("\n").trimEnd()
                    return RepetitionCheckResult(true, truncated, "ab_cycle_repeat")
                }
            }

            nonBlankIndices += idx
            normLines += norm
        }

        // Inline n-gram loop detector with exact offset truncation
        val tokenMatches = Regex("\\S+").findAll(visibleText).toList()
        if (tokenMatches.size >= 36) {
            val windowStart = (tokenMatches.size - 220).coerceAtLeast(0)
            val window = tokenMatches.subList(windowStart, tokenMatches.size)
            val normWords = window.map { it.value.lowercase(Locale.ROOT) }
            val ngramFirstPos = HashMap<String, Int>()
            val ngramCounts = HashMap<String, Int>()
            for (i in 0..(normWords.size - 8)) {
                val gram = normWords.subList(i, i + 8).joinToString(" ")
                val c = (ngramCounts[gram] ?: 0) + 1
                ngramCounts[gram] = c
                if (c == 1) {
                    ngramFirstPos[gram] = i
                } else if (c >= 3) {
                    val cutCharOffset = window[i].range.first
                    val truncated = visibleText.substring(0, cutCharOffset).trimEnd()
                    return RepetitionCheckResult(true, sanitize(truncated), "ngram_loop")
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
        var inCodeFence = false

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                out += line
                continue
            }
            if (inCodeFence) {
                out += line
                continue
            }
            if (trimmed.isEmpty()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                continue
            }
            val norm = normalizeUnit(trimmed)
            if (norm.length >= 20) {
                val isDup = seenNorms.any { jaccardSimilarity(norm, it) >= 0.92 }
                if (isDup) continue
                seenNorms += norm
            }
            out += line
        }
        return out.joinToString("\n").trim()
    }

    fun sanitizeForHistory(assistantText: String): String {
        val original = assistantText.trim()
        if (original.isEmpty()) return ""
        val cleaned = sanitize(original)
        if (original.length > 180 && cleaned.length < original.length * 0.40) {
            return cleaned.take(220).trim()
        }
        return cleaned
    }
}
