package com.blueocean.ai.voice

data class SpeechSegment(
    val text: String,
    val isParagraphBreakAfter: Boolean = false
)

/**
 * Stateful, zero-drop incremental sentence segmenter for streaming LLM tokens.
 * Re-anchors safely if upstream sanitization shortens earlier text (e.g., stripping a markdown URL
 * or citation bracket) and guarantees flushFinal() never drops trailing words.
 */
class VoiceSpeechSegmenter {
    companion object {
        private val ABBREVIATIONS = setOf(
            "dr.", "mr.", "mrs.", "ms.", "jr.", "sr.", "st.", "prof.",
            "u.s.", "u.k.", "u.s.a.", "e.g.", "i.e.", "vs.", "etc.",
            "inc.", "ltd.", "co.", "ave.", "blvd.", "rd.", "no.", "fig.",
            "vol.", "capt.", "gen.", "sen.", "rep.", "gov.", "a.m.", "p.m.",
            "ph.d.", "m.d.", "b.a.", "b.s.", "m.s."
        )
        private val TRAILING_CLOSERS = setOf('"', '\'', ')', ']')
    }

    private val emitted = mutableListOf<String>()
    private var rawConsumedIndex = 0

    fun reset() {
        emitted.clear()
        rawConsumedIndex = 0
    }

    fun drainReady(sanitizedVisibleWithParagraphs: String): List<SpeechSegment> {
        if (sanitizedVisibleWithParagraphs.isEmpty()) return emptyList()
        if (rawConsumedIndex > sanitizedVisibleWithParagraphs.length) {
            rawConsumedIndex = reanchorIndex(sanitizedVisibleWithParagraphs)
        } else if (emitted.isNotEmpty() && rawConsumedIndex > 0) {
            // Also guard against earlier prefix shrinking while total length still exceeds rawConsumedIndex
            val last = emitted.last()
            val expectedEnd = findEndAfterEmitted(sanitizedVisibleWithParagraphs, last)
            if (expectedEnd != null && expectedEnd < rawConsumedIndex) {
                rawConsumedIndex = expectedEnd
            }
        }

        val out = mutableListOf<SpeechSegment>()
        while (rawConsumedIndex < sanitizedVisibleWithParagraphs.length) {
            val tail = sanitizedVisibleWithParagraphs.substring(rawConsumedIndex)
            val split = findNextBoundary(tail) ?: break
            val candidate = tail.substring(0, split.endExclusive)
                .replace(Regex("\\s+"), " ")
                .trim()
            rawConsumedIndex += split.consumeLength
            if (candidate.isNotBlank()) {
                emitted += candidate
                out += SpeechSegment(candidate, isParagraphBreakAfter = split.isParagraphBreak)
            }
        }
        return out
    }

    fun flushFinal(sanitizedFinalWithParagraphs: String): List<SpeechSegment> {
        if (sanitizedFinalWithParagraphs.isBlank()) return emptyList()
        val ready = drainReady(sanitizedFinalWithParagraphs).toMutableList()
        val start = rawConsumedIndex.coerceIn(0, sanitizedFinalWithParagraphs.length)
        val remainder = sanitizedFinalWithParagraphs.substring(start)
            .replace(Regex("\\s+"), " ")
            .trim()
        rawConsumedIndex = sanitizedFinalWithParagraphs.length
        if (remainder.isNotBlank()) {
            emitted += remainder
            ready += SpeechSegment(remainder, isParagraphBreakAfter = false)
        }
        return ready
    }

    fun emittedSentences(): List<String> = emitted.toList()

    private fun reanchorIndex(current: String): Int {
        val last = emitted.lastOrNull() ?: return 0
        return findEndAfterEmitted(current, last) ?: current.length
    }

    private fun findEndAfterEmitted(current: String, lastEmitted: String): Int? {
        val idx = current.lastIndexOf(lastEmitted)
        if (idx < 0) return null
        var pos = idx + lastEmitted.length
        while (pos < current.length && current[pos].isWhitespace()) pos++
        return pos.coerceAtMost(current.length)
    }

    private data class Boundary(
        val endExclusive: Int,
        val consumeLength: Int,
        val isParagraphBreak: Boolean
    )

    private fun findNextBoundary(text: String): Boundary? {
        for (i in 0 until text.length) {
            val ch = text[i]

            if (ch == '\n') {
                var j = i + 1
                var sawSecondNewline = false
                while (j < text.length && (text[j] == ' ' || text[j] == '\t' || text[j] == '\r' || text[j] == '\n')) {
                    if (text[j] == '\n') sawSecondNewline = true
                    j++
                }
                if (sawSecondNewline && i > 0) {
                    val seg = text.substring(0, i)
                    if (seg.any { it.isLetterOrDigit() }) {
                        return Boundary(endExclusive = i, consumeLength = j, isParagraphBreak = true)
                    }
                }
                continue
            }

            if (ch == '.' || ch == '?' || ch == '!') {
                if (ch == '.' && i + 1 < text.length && text[i + 1] == '.') continue
                if (ch == '.' && i > 0 && text[i - 1] == '.' && (i + 1 >= text.length || !text[i + 1].isWhitespace())) continue

                if (ch == '.') {
                    val prevDigit = i > 0 && text[i - 1].isDigit()
                    val nextDigit = i + 1 < text.length && text[i + 1].isDigit()
                    if (prevDigit && nextDigit) continue
                }

                var end = i + 1
                while (end < text.length && text[end] in TRAILING_CLOSERS) {
                    end++
                }

                if (end >= text.length) return null
                val next = text[end]
                if (!next.isWhitespace()) continue

                if (ch == '.' && isAbbreviationOrInitial(text, i)) continue

                var consume = end
                var newlineCount = 0
                while (consume < text.length && text[consume].isWhitespace()) {
                    if (text[consume] == '\n') newlineCount++
                    consume++
                }

                val segment = text.substring(0, end)
                if (!segment.any { it.isLetterOrDigit() }) continue

                return Boundary(
                    endExclusive = end,
                    consumeLength = consume,
                    isParagraphBreak = newlineCount >= 2
                )
            }
        }
        return null
    }

    private fun isAbbreviationOrInitial(text: String, dotIndex: Int): Boolean {
        var wordStart = dotIndex
        while (wordStart > 0 && !text[wordStart - 1].isWhitespace() && text[wordStart - 1] !in setOf('(', '[', '"', '\'')) {
            wordStart--
        }
        val token = text.substring(wordStart, dotIndex + 1).lowercase()
        if (token in ABBREVIATIONS) return true
        if (token.length == 2 && token[0].isLetter() && token[1] == '.') return true
        return false
    }
}
