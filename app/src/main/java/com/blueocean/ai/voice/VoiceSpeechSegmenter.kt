package com.blueocean.ai.voice

data class SpeechSegment(
    val text: String,
    val isParagraphBreakAfter: Boolean = false
)

/**
 * Normalizes typography and symbols into clean ASCII-friendly spoken text for Kokoro-82M so
 * unknown Unicode glyphs (curly quotes, em-dashes, ellipses, zero-width chars, percent/ampersands)
 * never trigger silent word drops in the phonemizer, and splits overly long sentences (>180 chars)
 * at natural clause boundaries so Kokoro never hits its 510-phoneme silent truncation ceiling.
 */
object KokoroTextNormalizer {
    const val MAX_KOKORO_CHARS = 180

    private val zeroWidthRegex = Regex("[\\u200B-\\u200D\\uFEFF\\u00AD]")
    private val whitespaceRegex = Regex("\\s+")
    private val markdownLinkRegex = Regex("\\[([^\\]]+)]\\(https?://[^\\s)]+\\)")
    private val dollarAmountRegex = Regex("\\$(\\d+(?:\\.\\d+)?)")
    private val fahrenheitRegex = Regex("(\\d)\\s*°\\s*F\\b")
    private val celsiusRegex = Regex("(\\d)\\s*°\\s*C\\b")
    private val percentRegex = Regex("(\\d)%")
    private val wordAmpersandRegex = Regex("(?<=\\w)&(?=\\w)")
    private val markdownSymbolRegex = Regex("[*_`~#]")
    private val spaceBeforePunctRegex = Regex(" ([.,?!;:])")

    fun normalizeForTts(raw: String): String {
        if (raw.isBlank()) return ""
        var s = raw
            .replace(zeroWidthRegex, "")
            .replace(markdownLinkRegex, "$1")
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace("\u2026", "...")
            .replace("\u2014", ", ")
            .replace("\u2013", ", ")
            .replace("→", " to ")
            .replace("•", " ")
            .replace(dollarAmountRegex, "$1 dollars")
            .replace(fahrenheitRegex, "$1 degrees Fahrenheit")
            .replace(celsiusRegex, "$1 degrees Celsius")
            .replace("°", " degrees ")
            .replace(percentRegex, "$1 percent")
            .replace(" & ", " and ")
            .replace(wordAmpersandRegex, " and ")
            .replace(" = ", " equals ")
            .replace(" + ", " plus ")
            .replace(markdownSymbolRegex, "")
            .replace(whitespaceRegex, " ")
            .replace(spaceBeforePunctRegex, "$1")
            .trim()
        // Strip leading stray punctuation left by removed markdown
        s = s.trimStart(',', ';', ':', '-')
            .trim()
        return s
    }

    /**
     * Splits any single sentence exceeding [maxChars] at natural clause boundaries (semicolon,
     * colon, comma, or conjunction) and falls back to word boundaries so zero words are ever
     * dropped or truncated by Kokoro-82M.
     */
    fun splitLongUtterance(text: String, maxChars: Int = MAX_KOKORO_CHARS): List<String> {
        val clean = normalizeForTts(text)
        if (clean.isEmpty()) return emptyList()
        if (clean.length <= maxChars) return listOf(clean)

        val chunks = mutableListOf<String>()
        var remaining = clean
        while (remaining.length > maxChars) {
            val window = remaining.substring(0, maxChars)
            val minSplit = (maxChars * 0.45).toInt()
            // Prefer clause boundary (; : ,) in the latter half of the window
            var splitIdx = -1
            for (punct in listOf("; ", ": ", ", ", " - ")) {
                val idx = window.lastIndexOf(punct)
                if (idx >= minSplit) {
                    splitIdx = idx + punct.length
                    break
                }
            }
            if (splitIdx < 0) {
                val spaceIdx = window.lastIndexOf(' ')
                splitIdx = if (spaceIdx >= minSplit) spaceIdx + 1 else maxChars
            }
            val head = remaining.substring(0, splitIdx).trim()
            if (head.isNotEmpty()) chunks += head
            remaining = remaining.substring(splitIdx).trim()
        }
        if (remaining.isNotEmpty()) chunks += remaining
        return chunks
    }
}

/**
 * Stateful, zero-drop incremental sentence segmenter for streaming LLM tokens.
 *
 * v2.2.0 Hardening:
 * - Re-anchors by exact substring AND normalized word-sequence matching if upstream sanitization
 *   mutates earlier punctuation/markdown mid-stream, guaranteeing zero skipped words.
 * - Automatically splits segments >180 chars at clause boundaries via [KokoroTextNormalizer]
 *   so Kokoro-82M never hits its 510-phoneme silent truncation limit.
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
        private val WORD_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")
        private val SEGMENT_WHITESPACE_REGEX = Regex("\\s+")
    }

    private val emitted = mutableListOf<String>()
    private val emittedRawSlices = mutableListOf<String>()
    private var rawConsumedIndex = 0
    private var lastSliceStartIndex = 0

    fun reset() {
        emitted.clear()
        emittedRawSlices.clear()
        rawConsumedIndex = 0
        lastSliceStartIndex = 0
    }

    fun drainReady(sanitizedVisibleWithParagraphs: String): List<SpeechSegment> {
        if (sanitizedVisibleWithParagraphs.isEmpty()) return emptyList()
        reanchorIfShifted(sanitizedVisibleWithParagraphs)

        val out = mutableListOf<SpeechSegment>()
        while (rawConsumedIndex < sanitizedVisibleWithParagraphs.length) {
            val tail = sanitizedVisibleWithParagraphs.substring(rawConsumedIndex)
            val split = findNextBoundary(tail, allowEarlyFirstClause = emitted.isEmpty()) ?: break
            val rawCandidate = tail.substring(0, split.endExclusive)
                .replace(SEGMENT_WHITESPACE_REGEX, " ")
                .trim()
            val sliceStart = rawConsumedIndex
            rawConsumedIndex += split.consumeLength
            if (rawCandidate.isNotBlank()) {
                lastSliceStartIndex = sliceStart
                emittedRawSlices += rawCandidate
                val chunks = KokoroTextNormalizer.splitLongUtterance(rawCandidate)
                chunks.forEachIndexed { idx, chunk ->
                    emitted += chunk
                    val isLastChunk = idx == chunks.lastIndex
                    out += SpeechSegment(
                        text = chunk,
                        isParagraphBreakAfter = isLastChunk && split.isParagraphBreak
                    )
                }
            }
        }
        return out
    }

    fun flushFinal(sanitizedFinalWithParagraphs: String): List<SpeechSegment> {
        if (sanitizedFinalWithParagraphs.isBlank()) return emptyList()
        val ready = drainReady(sanitizedFinalWithParagraphs).toMutableList()
        val start = rawConsumedIndex.coerceIn(0, sanitizedFinalWithParagraphs.length)
        val remainder = sanitizedFinalWithParagraphs.substring(start)
            .replace(SEGMENT_WHITESPACE_REGEX, " ")
            .trim()
        rawConsumedIndex = sanitizedFinalWithParagraphs.length
        if (remainder.isNotBlank()) {
            emittedRawSlices += remainder
            val chunks = KokoroTextNormalizer.splitLongUtterance(remainder)
            for (chunk in chunks) {
                emitted += chunk
                ready += SpeechSegment(chunk, isParagraphBreakAfter = false)
            }
        }
        return ready
    }

    fun emittedSentences(): List<String> = emitted.toList()

    private fun reanchorIfShifted(current: String) {
        if (emittedRawSlices.isEmpty()) {
            if (rawConsumedIndex > current.length) rawConsumedIndex = 0
            return
        }
        val lastRaw = emittedRawSlices.last()
        val exactEnd = findEndAfterEmitted(current, lastRaw)
        if (exactEnd != null) {
            if (exactEnd != rawConsumedIndex) {
                rawConsumedIndex = exactEnd
            }
            return
        }
        // Fallback: anchor by matching the last 3 normalized words of the last emitted slice
        // so punctuation/markdown shifts never overshoot and skip words.
        val wordAnchored = findEndByTrailingWords(current, lastRaw)
        if (wordAnchored != null) {
            rawConsumedIndex = wordAnchored
        } else if (rawConsumedIndex > current.length) {
            rawConsumedIndex = current.length
        }
    }

    private fun findEndAfterEmitted(current: String, lastEmitted: String): Int? {
        // Search forward near the previous slice start so repeated short phrases ("Yes.", "Got it.")
        // NEVER jump ahead to a later occurrence and skip intervening sentences.
        val searchStart = (lastSliceStartIndex - 48).coerceAtLeast(0).coerceAtMost(current.length)
        val idx = current.indexOf(lastEmitted, startIndex = searchStart)
        if (idx < 0) return null
        // Guard against jumping far ahead if the original occurrence was edited away
        if (idx > rawConsumedIndex + 64) return null
        var pos = idx + lastEmitted.length
        while (pos < current.length && current[pos].isWhitespace()) pos++
        return pos.coerceAtMost(current.length)
    }

    private fun findEndByTrailingWords(current: String, lastEmitted: String): Int? {
        val needleWords = WORD_TOKEN_REGEX.findAll(lastEmitted.lowercase()).map { it.value }.toList()
        if (needleWords.isEmpty()) return null
        val tailNeedles = needleWords.takeLast(minOf(3, needleWords.size))
        val windowStart = (lastSliceStartIndex - 48).coerceAtLeast(0).coerceAtMost(current.length)
        val windowEnd = (rawConsumedIndex + 64).coerceAtMost(current.length)
        if (windowEnd <= windowStart) return null
        val hayMatches = WORD_TOKEN_REGEX.findAll(current.substring(windowStart, windowEnd).lowercase()).toList()
        if (hayMatches.size < tailNeedles.size) return null

        for (i in 0..(hayMatches.size - tailNeedles.size)) {
            var matched = true
            for (k in tailNeedles.indices) {
                if (hayMatches[i + k].value != tailNeedles[k]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                var pos = windowStart + hayMatches[i + tailNeedles.size - 1].range.last + 1
                while (pos < current.length && (current[pos] in setOf('.', '?', '!', ',', ';', ':', '"', '\'', ')', ']'))) {
                    pos++
                }
                while (pos < current.length && current[pos].isWhitespace()) pos++
                return pos.coerceAtMost(current.length)
            }
        }
        return null
    }

    private data class Boundary(
        val endExclusive: Int,
        val consumeLength: Int,
        val isParagraphBreak: Boolean
    )

    private fun findNextBoundary(text: String, allowEarlyFirstClause: Boolean = false): Boundary? {
        for (i in 0 until text.length) {
            val ch = text[i]

            if (ch == '\n') {
                var j = i + 1
                var sawSecondNewline = false
                while (j < text.length && (text[j] == ' ' || text[j] == '\t' || text[j] == '\r' || text[j] == '\n')) {
                    if (text[j] == '\n') sawSecondNewline = true
                    j++
                }
                val nextIsListItem = j < text.length && (
                    text[j] == '-' || text[j] == '*' || text[j] == '•' ||
                        (text[j].isDigit() && j + 1 < text.length && (text[j + 1] == '.' || text[j + 1] == ')'))
                )
                if ((sawSecondNewline || nextIsListItem) && i > 0) {
                    val seg = text.substring(0, i)
                    if (seg.any { it.isLetterOrDigit() }) {
                        return Boundary(endExclusive = i, consumeLength = j, isParagraphBreak = sawSecondNewline)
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
        // Early first-clause flush: if sentence 1 is running long (>55 chars), emit at a natural
        // clause boundary (", ", "; ", ": ", " - ") so Kokoro starts speaking immediately while
        // the rest of the sentence and subsequent sentences continue streaming.
        if (allowEarlyFirstClause && text.length >= 58) {
            for (punct in listOf("; ", ": ", ", ", " - ")) {
                val idx = text.indexOf(punct, startIndex = 24)
                if (idx >= 24 && idx + punct.length < text.length) {
                    val end = idx + punct.trimEnd().length
                    val consume = idx + punct.length
                    val seg = text.substring(0, end)
                    if (seg.any { it.isLetterOrDigit() }) {
                        return Boundary(endExclusive = end, consumeLength = consume, isParagraphBreak = false)
                    }
                }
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
