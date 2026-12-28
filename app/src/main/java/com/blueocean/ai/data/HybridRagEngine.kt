package com.blueocean.ai.data

import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import kotlin.math.sqrt

data class RankedPassage(
    val sourceIndex: Int,
    val title: String,
    val url: String,
    val domain: String,
    val text: String,
    val score: Double,
    val isNews: Boolean = false
)

/**
 * On-device Hybrid RAG engine combining lexical term overlap with hashed dense
 * cosine similarity via Reciprocal Rank Fusion (RRF), plus time-sensitive news boosting
 * so live news headlines outrank evergreen Wikipedia backgrounds on current-events queries.
 */
object HybridRagEngine {
    private const val VEC_DIM = 128

    fun chunkText(text: String, chunkSize: Int = 550, overlap: Int = 80): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= chunkSize) return listOf(clean)
        val out = mutableListOf<String>()
        var start = 0
        while (start < clean.length) {
            val end = minOf(clean.length, start + chunkSize)
            out += clean.substring(start, end).trim()
            if (end == clean.length) break
            start = (end - overlap).coerceAtLeast(start + 1)
        }
        return out
    }

    private val stopWords = setOf(
        "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
        "have", "has", "had", "not", "but", "what", "when", "where", "who", "how",
        "why", "can", "could", "would", "should", "will", "about", "into", "over",
        "after", "before", "between", "through", "during", "your", "our", "their",
        "there", "here", "just", "than", "then", "them", "they", "you", "its", "out",
        "all", "any", "some", "more", "most", "other", "such", "only", "very", "also"
    )

    private fun tokenize(text: String): List<String> =
        text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 2 && it !in stopWords }

    private fun embedHashed(tokens: List<String>): FloatArray {
        val v = FloatArray(VEC_DIM)
        for (t in tokens) {
            val h = t.hashCode()
            val idx = (h and 0x7FFFFFFF) % VEC_DIM
            v[idx] += if ((h and 1) == 0) 1f else -1f
        }
        var norm = 0f
        for (x in v) norm += x * x
        val inv = if (norm > 1e-6f) 1f / sqrt(norm) else 0f
        for (i in v.indices) v[i] *= inv
        return v
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    fun rankPassages(
        query: String,
        sources: List<WebSource>,
        topK: Int = 5,
        isTimeSensitive: Boolean = WebSearchEngine.isTimeSensitiveQuery(query)
    ): List<RankedPassage> {
        val qTokens = tokenize(query)
        val qSet = qTokens.toSet()
        val qVec = embedHashed(qTokens)

        val candidates = mutableListOf<RankedPassage>()
        for (src in sources) {
            val isNews = src.provider.contains("News", ignoreCase = true)
            val isWiki = src.domain.contains("wikipedia.org", ignoreCase = true) || src.provider.equals("Wikipedia", ignoreCase = true)

            val body = src.fullText.ifBlank { src.snippet }
            val chunks = chunkText(body).take(3)
            for (chunk in chunks) {
                val cTokens = tokenize(chunk)
                if (cTokens.isEmpty()) continue
                val overlapCount = cTokens.count { it in qSet }
                if (qSet.isNotEmpty() && overlapCount == 0) continue
                val lexicalHits = overlapCount.toDouble() / (cTokens.size + 12.0)
                val denseSim = cosine(qVec, embedHashed(cTokens)).coerceAtLeast(0.0)
                val providerBias = when {
                    isTimeSensitive && isNews && overlapCount > 0 -> 0.15
                    isTimeSensitive && isWiki -> -0.15
                    else -> 0.0
                }
                candidates += RankedPassage(
                    sourceIndex = src.index,
                    title = src.title,
                    url = src.url,
                    domain = src.domain,
                    text = chunk,
                    score = (lexicalHits * 0.6 + denseSim * 0.4 + providerBias).coerceAtLeast(0.0),
                    isNews = isNews
                )
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val byCombined = candidates.sortedByDescending { it.score }
        val rrfK = 60.0
        return byCombined.mapIndexed { idx, p ->
            p.copy(score = 1.0 / (rrfK + idx + 1.0) + p.score)
        }.sortedByDescending { it.score }.take(topK)
    }

    fun formatSourcesForPrompt(passages: List<RankedPassage>): String {
        if (passages.isEmpty()) return ""
        return passages.joinToString("\n\n") { p ->
            val tag = if (p.isNews) "[LATEST NEWS] " else "[REFERENCE] "
            "[${p.sourceIndex}] $tag(${p.domain} — ${p.title}): ${p.text}"
        }
    }
}
