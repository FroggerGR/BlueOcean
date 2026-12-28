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
    private val CITATION_REGEX = Regex("\\[(\\d{1,2})]")

    fun verify(rawAnswer: String, sources: List<WebSource>): VerifiedAnswer {
        val validIndices = sources.map { it.index }.toSet()
        val foundValid = linkedSetOf<Int>()
        var stripped = 0

        val cleaned = CITATION_REGEX.replace(rawAnswer) { match ->
            val idx = match.groupValues[1].toIntOrNull()
            if (idx != null && idx in validIndices) {
                foundValid += idx
                match.value
            } else {
                stripped++
                ""
            }
        }
        return VerifiedAnswer(
            sanitizedText = cleaned.replace(Regex(" {2,}"), " ").trim(),
            citedIndices = foundValid.toList().sorted(),
            strippedPhantomCount = stripped
        )
    }
}
