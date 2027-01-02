package com.blueocean.ai.search

data class VerifiedAnswer(
    val sanitizedText: String,
    val citedIndices: List<Int>,
    val strippedPhantomCount: Int
)

/**
 * Deterministic citation post-pass: verifies every inline [n] marker against the actual
 * retrieved source set and strips hallucinated out-of-range indices.
 */
object CitationVerifier {
    private val CITATION_REGEX = Regex("(?<![A-Za-z0-9_])\\[(\\d{1,2}(?:\\s*[,–-]\\s*\\d{1,2})*)]")
    private val CODE_BLOCK_REGEX = Regex("```[\\s\\S]*?```|`[^`\\n]+`")
    private val RANGE_SPLIT_REGEX = Regex("[–-]")
    private val EMPTY_GAP_BEFORE_PUNCT_REGEX = Regex(" +([.,;:!?])")

    fun verify(rawAnswer: String, sources: List<WebSource>): VerifiedAnswer {
        val validIndices = sources.map { it.index }.toSet()
        val foundValid = linkedSetOf<Int>()
        var stripped = 0

        val codeRanges = buildList {
            CODE_BLOCK_REGEX.findAll(rawAnswer).forEach { add(it.range) }
        }
        val cleaned = CITATION_REGEX.replace(rawAnswer) { match ->
            if (codeRanges.any { match.range.first in it }) return@replace match.value
            val prevChar = if (match.range.first > 0) rawAnswer.substring(0, match.range.first).trimEnd().lastOrNull() else null
            if (prevChar == '=' || prevChar == ':') return@replace match.value
            val rawGroup = match.groupValues[1]
            if (rawGroup.trim() == "0") return@replace match.value
            val kept = mutableListOf<Int>()
            for (part in rawGroup.split(",")) {
                val p = part.trim()
                val rangeParts = p.split(RANGE_SPLIT_REGEX)
                if (rangeParts.size == 2) {
                    val start = rangeParts[0].trim().toIntOrNull()
                    val end = rangeParts[1].trim().toIntOrNull()
                    if (start != null && end != null && start <= end && end - start <= 15) {
                        for (n in start..end) {
                            if (n in validIndices) {
                                kept += n
                                foundValid += n
                            } else {
                                stripped++
                            }
                        }
                        continue
                    }
                }
                val idx = p.toIntOrNull()
                if (idx != null && idx in validIndices) {
                    kept += idx
                    foundValid += idx
                } else {
                    stripped++
                }
            }
            if (kept.isEmpty()) "" else "[${kept.distinct().joinToString(", ")}]"
        }
        val finalClean = if (stripped > 0) {
            cleaned.replace(EMPTY_GAP_BEFORE_PUNCT_REGEX, "$1").trim()
        } else {
            cleaned.trim()
        }
        return VerifiedAnswer(
            sanitizedText = finalClean,
            citedIndices = foundValid.toList().sorted(),
            strippedPhantomCount = stripped
        )
    }
}
