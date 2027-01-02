package com.blueocean.ai.engine

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ThinkingLevel(
    val label: String,
    val maxOutputTokens: Int,
    val temperature: Float,
    val topP: Float,
    val topK: Int,
    val searchSubQueries: Int,
    val enableVerifierPass: Boolean,
    val allowsThinking: Boolean,
    val thinkBudgetFraction: Float
) {
    // 5-tier hardware-pushing thinking ladder:
    // OFF/LOW disable <think> for instant responses; MED/HIGH/XHIGH scale thinking up to ~50% of active context.
    OFF("OFF", 2048, 0.68f, 0.82f, 20, 1, false, false, 0f),
    LOW("LOW", 3072, 0.70f, 0.84f, 24, 2, false, false, 0f),
    MED("MED", 4096, 0.72f, 0.86f, 28, 3, false, true, 0.30f),
    HIGH("HIGH", 6144, 0.74f, 0.87f, 32, 4, true, true, 0.42f),
    XHIGH("XHIGH", 12288, 0.75f, 0.88f, 36, 6, true, true, 0.50f);

    fun maxThinkTokens(activeContextTokens: Int): Int {
        if (!allowsThinking) return 0
        val contextCap = (activeContextTokens * thinkBudgetFraction).toInt()
        val outputCap = (maxOutputTokens * 0.70f).toInt()
        return minOf(contextCap, outputCap).coerceAtLeast(512)
    }

    companion object {
        fun fromName(raw: String?): ThinkingLevel =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: OFF
    }
}

enum class SessionMode(val label: String) {
    CHAT("Chat"),
    TASK("Task")
}

data class ThreadTurn(
    val user: String,
    val assistant: String
)

/**
 * Smart relevance-gated & boundary-isolated context window manager:
 * 1) Sanitizes prior turns with RepetitionGuard so past loops never poison future turns.
 * 2) Keeps only the 2 most recent turns as concise verbatim turns (<= 420 chars each).
 * 3) Reaches back across the entire thread for older turns matching currentQuery keywords,
 *    placing them in a clearly marked ALREADY ANSWERED reference memory block.
 */
object ContextWindowManager {
    private const val MAX_VERBATIM_TURNS = 2
    private const val MAX_RELEVANT_OLDER = 4
    private const val TOTAL_HISTORY_CHAR_BUDGET = 2400

    private val stopWords = setOf(
        "the", "and", "for", "that", "this", "with", "from", "have", "what", "when", "where",
        "which", "about", "into", "your", "just", "make", "tell", "give", "more", "some", "also",
        "then", "than", "them", "they", "been", "were", "will", "would", "could", "should", "can"
    )

    private val invalidAnswerPrefixes = listOf(
        "no output generated",
        "local engine notice:",
        "failed to connect"
    )

    fun isValidTurn(turn: ThreadTurn): Boolean {
        val ans = RepetitionGuard.sanitizeForHistory(turn.assistant)
        if (ans.isEmpty()) return false
        val lower = ans.lowercase()
        return invalidAnswerPrefixes.none { lower.startsWith(it) }
    }

    data class WeightedContext(
        val olderDigest: String,
        val verbatimTurns: List<ThreadTurn>
    )

    private fun extractKeywords(text: String): Set<String> = text
        .lowercase(Locale.US)
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 3 && it !in stopWords }
        .toSet()

    fun buildWeightedHistory(
        allTurns: List<ThreadTurn>,
        currentQuery: String = "",
        charBudget: Int = TOTAL_HISTORY_CHAR_BUDGET
    ): WeightedContext {
        val clean = allTurns.map { t ->
            ThreadTurn(t.user.trim(), RepetitionGuard.sanitizeForHistory(t.assistant))
        }.filter { isValidTurn(it) }
        if (clean.isEmpty()) return WeightedContext("", emptyList())

        val recentSlice = clean.takeLast(MAX_VERBATIM_TURNS)
        val olderSlice = if (clean.size > MAX_VERBATIM_TURNS) {
            clean.dropLast(MAX_VERBATIM_TURNS)
        } else {
            emptyList()
        }

        val queryKeywords = extractKeywords(currentQuery)
        val olderSelected = if (olderSlice.isNotEmpty()) {
            if (queryKeywords.isNotEmpty()) {
                val scored = olderSlice.mapIndexed { idx, turn ->
                    val turnKw = extractKeywords("${turn.user} ${turn.assistant}")
                    val overlap = queryKeywords.count { it in turnKw }
                    Triple(idx, overlap, turn)
                }
                val relevant = scored.filter { it.second > 0 }
                    .sortedWith(compareByDescending<Triple<Int, Int, ThreadTurn>> { it.second }.thenByDescending { it.first })
                    .take(MAX_RELEVANT_OLDER)
                    .sortedBy { it.first }
                    .map { it.third }
                relevant.ifEmpty { olderSlice.takeLast(2) }
            } else {
                olderSlice.takeLast(3)
            }
        } else {
            emptyList()
        }

        val olderDigest = if (olderSelected.isNotEmpty()) {
            olderSelected.joinToString("\n") { t ->
                val q = t.user.replace('\n', ' ').trim().take(85)
                val a = t.assistant.replace('\n', ' ').trim().take(130)
                "- [Already Answered] Topic: \"$q\" -> Key fact: \"$a\""
            }
        } else {
            ""
        }

        val selectedReversed = mutableListOf<ThreadTurn>()
        var remaining = charBudget - olderDigest.length.coerceAtMost(900)
        for (turn in recentSlice.reversed()) {
            val uText = turn.user.trim().take(320)
            val aText = turn.assistant.trim().take(400)
            val cost = uText.length + aText.length
            if (selectedReversed.isNotEmpty() && cost > remaining) break
            selectedReversed.add(ThreadTurn(uText, aText))
            remaining -= cost
        }

        return WeightedContext(
            olderDigest = olderDigest,
            verbatimTurns = selectedReversed.reversed()
        )
    }
}

/**
 * Strict separator between backend hidden thinking (<think>...</think>) and frontend user response,
 * plus Tier 2 autonomous in-thinking [SEARCH: query] trigger extraction and zero-leak monologue filtering.
 */
object ResponseCleaner {
    private val closedThinkRegex = Regex(
        "(?:<\\s*think\\s*>[\\s\\S]*?</\\s*think\\s*>|<\\s*thought\\s*>[\\s\\S]*?</\\s*thought\\s*>|<\\s*reasoning\\s*>[\\s\\S]*?</\\s*reasoning\\s*>|<\\|?channel\\|?>\\s*(?:thought|thinking|reasoning|analysis)\\b[\\s\\S]*?<\\|?\\s*channel\\s*\\|>|<\\|thought\\|>[\\s\\S]*?<\\|/thought\\|>)",
        RegexOption.IGNORE_CASE
    )
    private val openThinkTagRegex = Regex(
        "(?:<\\s*(?:think|thought|reasoning)\\s*>|<\\|?channel\\|?>\\s*(?:thought|thinking|reasoning|analysis)\\b|<\\|thought\\|>)",
        RegexOption.IGNORE_CASE
    )
    private val closeThinkTagRegex = Regex(
        "(?:</\\s*(?:think|thought|reasoning)\\s*>|<\\|?\\s*channel\\s*\\|>|<\\|/thought\\|>)",
        RegexOption.IGNORE_CASE
    )
    private val anyThinkTagRegex = Regex(
        "(?:</?\\s*(?:think|thought|reasoning)\\s*>|<\\|?channel\\|?>\\s*(?:thought|thinking|reasoning|analysis)?\\b|<\\|?\\s*channel\\s*\\|>|<\\|/?thought\\|?>|<\\|think\\|>)",
        RegexOption.IGNORE_CASE
    )

    private val specialTokenRegex = Regex(
        "(?:<\\|(?:im_start|im_end|endoftext|eot_id|start_header_id|end_header_id|assistant|user|system|thought|/thought|begin_of_text|end_of_text|think|/?channel)[^|]*\\|>|<\\|turn>(?:user|model|system|assistant)?\\b|<turn\\|>|<channel\\|>|<\\|channel>[^\\n<]*|<\\|\"\\|>|<(?:start_of_turn|end_of_turn)>(?:\\s*(?:user|model|system)\\b)?)",
        RegexOption.IGNORE_CASE
    )

    // Strips incomplete streaming tags at the tail so partial "<th", "<tho", "<chan", "</reas", "<|im_", or "[SEARCH:" never flicker in UI
    private val partialTagTailRegex = Regex(
        "(?:</?(?:t(?:h(?:i(?:n(?:k)?)?|o(?:u(?:g(?:h(?:t)?)?)?)?)?)?|r(?:e(?:a(?:s(?:o(?:n(?:i(?:n(?:g)?)?)?)?)?)?)?)?|c(?:h(?:a(?:n(?:n(?:e(?:l)?)?)?)?)?)?|b(?:l(?:u(?:e(?:o(?:c(?:e(?:a(?:n(?:_(?:f(?:i(?:l(?:e)?)?)?)?)?)?)?)?)?)?)?)?)?)?|<\\|[a-z0-9_/|>]*|<turn\\|?|<channel\\|?|<\\|(?:\")?|\\[S(?:E(?:A(?:R(?:C(?:H(?::[^\\]]*)?)?)?)?)?)?)\\s*$",
        RegexOption.IGNORE_CASE
    )

    private val leadingMetaLabelRegex = Regex(
        "^(?:(?:thinking\\s*process|internal\\s*thought|thought\\s*process|chain\\s*of\\s*thought|reasoning|analysis|scratchpad|draft\\s*response|final\\s*answer|final\\s*response|answer|response|output)\\s*[:\\-]\\s*)+",
        RegexOption.IGNORE_CASE
    )

    private val bareThoughtHeaderRegex = Regex(
        "^(?:thought|internal\\s*thought|thinking\\s*process|chain\\s*of\\s*thought|reasoning)\\s*(?:\\r?\\n|$)",
        RegexOption.IGNORE_CASE
    )

    // Detects untagged internal monologue lines that small local models occasionally leak outside <think>
    private val monologueLineStartRegex = Regex(
        "^(?:" +
            "(?:(?:(?:okay|alright|hmm|wait)[,:\\s]+)?let'?s\\s+see|(?:(?:okay|alright|hmm|wait)[,:\\s]+)?let\\s+me\\s+(?:think|analyze|break\\s+down|figure\\s+out|review|consider|make\\s+sure|check))[,:.\\s]*" +
            "|(?:the\\s+user\\s+(?:is\\s+asking|asked|wants|said|just\\s+said|needs|mentioned|is\\s+looking))" +
            "|(?:user\\s*(?:'s)?\\s*(?:query|request|question|prompt|input|message)\\s*[:\\-])" +
            "|(?:i\\s+(?:need\\s+to|should|will|must|want\\s+to)\\s+(?:answer|respond|reply|provide|explain|keep\\s+it|keep\\s+this|sound|make\\s+sure|check|search|summarize|give\\s+a))" +
            "|(?:step\\s*\\d+\\s*[:.\\-]\\s*(?:understand|analyze|identify|check|determine|formulate|draft|verify))" +
            "|(?:constraints?\\s*[:\\-]|rules?\\s*[:\\-]|goal\\s*[:\\-]|tone\\s*[:\\-]|format\\s*[:\\-])" +
            ")",
        RegexOption.IGNORE_CASE
    )

    private val finalAnswerSplitRegex = Regex(
        "(?:^|\\n)\\s*(?:final\\s*answer|final\\s*response|spoken\\s*response|response\\s*to\\s*user)\\s*:\\s*",
        RegexOption.IGNORE_CASE
    )

    private val fileBlockRegex = Regex(
        "<blueocean_file\\s+name=\"([^\"]+)\"\\s*>([\\s\\S]*?)</blueocean_file>",
        RegexOption.IGNORE_CASE
    )
    private val openFileRegex = Regex("<blueocean_file\\s+name=\"([^\"]+)\"\\s*>[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val closedToolCallBlockRegex = Regex(
        "(?:<tool_call>[\\s\\S]*?</tool_call>|<\\|tool_call_start\\|>[\\s\\S]*?<\\|tool_call_end\\|>|<\\|tool_call>[\\s\\S]*?<tool_call\\|>|<\\|tool_response>[\\s\\S]*?<tool_response\\|>|<\\|tool>[\\s\\S]*?<tool\\|>|<tool_response>[\\s\\S]*?</tool_response>)",
        RegexOption.IGNORE_CASE
    )
    private val unclosedToolCallTailRegex = Regex(
        """(?:<tool_call>\s*(?:\{|<function=)|<\|tool_call_start\|>|<\|tool_call>\s*call:|<\|?tool_response>)[\s\S]*$""",
        RegexOption.IGNORE_CASE
    )
    private val partialToolTailRegex = Regex("(?:</?t(?:o(?:o(?:l(?:_(?:c(?:a(?:l(?:l)?)?)?)?)?)?)?)?|<\\|tool_call[a-z_|]*|<tool_call\\|?|<\\|tool_response[a-z_|]*|<tool_response\\|?)$", RegexOption.IGNORE_CASE)
    private val searchMarkerRegex = Regex("\\[SEARCH:\\s*([^\\]\\n]+)\\]", RegexOption.IGNORE_CASE)
    private val partialSearchMarkerRegex = Regex("\\[SEARCH:[^\\]]*$", RegexOption.IGNORE_CASE)
    private val whitespaceRunRegex = Regex("\\s+")
    private val multiSpaceRegex = Regex(" {2,}")
    private val numberedBulletRegex = Regex("^\\d+\\.\\s+")
    private val planningKeywordsRegex = Regex("(?:user|answer|tone|concise|contraction|markdown|bracket|search|mention|avoid|keep\\s+it|respond)", RegexOption.IGNORE_CASE)
    private val streamingThoughtPrefixRegex = Regex("^t(?:h(?:o(?:u(?:g(?:h(?:t)?)?)?)?)?)?$", RegexOption.IGNORE_CASE)

    fun isThinkingHidden(raw: String, thinkingPreOpened: Boolean = false): Boolean {
        val head = raw.trimStart().take(40)
        val effective = if (thinkingPreOpened && !openThinkTagRegex.containsMatchIn(head)) {
            "<think>\n$raw"
        } else {
            raw
        }
        val withoutClosed = effective.replace(closedThinkRegex, "")
        if (openThinkTagRegex.containsMatchIn(withoutClosed)) return true
        val noSpecial = withoutClosed.replace(specialTokenRegex, "").trimStart()
        return bareThoughtHeaderRegex.containsMatchIn(noSpecial) &&
            !finalAnswerSplitRegex.containsMatchIn(noSpecial)
    }

    fun extractBackendThinking(raw: String, thinkingPreOpened: Boolean = false): String {
        val head = raw.trimStart().take(40)
        val effective = if (thinkingPreOpened && !openThinkTagRegex.containsMatchIn(head)) {
            "<think>\n$raw"
        } else {
            raw
        }
        val closed = closedThinkRegex.find(effective)?.value
        if (closed != null) {
            return closed.replace(anyThinkTagRegex, "").trim()
        }
        val openMatch = openThinkTagRegex.find(effective)
        if (openMatch != null) {
            return effective.substring(openMatch.range.last + 1).replace(anyThinkTagRegex, "").trim()
        }
        val noSpecial = effective.replace(specialTokenRegex, "").trimStart()
        val bareMatch = bareThoughtHeaderRegex.find(noSpecial)
        return if (bareMatch != null) {
            val afterHeader = noSpecial.substring(bareMatch.range.last + 1)
            val pivot = finalAnswerSplitRegex.find(afterHeader)
            (if (pivot != null) afterHeader.substring(0, pivot.range.first) else afterHeader).trim()
        } else {
            ""
        }
    }

    /** Extracts a Tier 2 autonomous [SEARCH: query] marker emitted inside hidden thinking. */
    fun extractSearchTrigger(raw: String, thinkingPreOpened: Boolean = false): String? {
        val thinking = extractBackendThinking(raw, thinkingPreOpened)
        if (thinking.isBlank()) return null
        val match = searchMarkerRegex.find(thinking) ?: return null
        val query = match.groupValues[1].trim().replace(whitespaceRunRegex, " ").take(120)
        return query.takeIf { it.length >= 2 }
    }

    fun stripSearchMarkers(text: String): String =
        text.replace(searchMarkerRegex, "")
            .replace(partialSearchMarkerRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()

    fun stripLeadingMonologue(text: String): String {
        var current = text.replace(specialTokenRegex, "").trimStart()
        if (current.isEmpty()) return ""

        // If the model wrote an explicit "Final Answer:" pivot after untagged reasoning, jump straight to it.
        val splitMatch = finalAnswerSplitRegex.findAll(current).lastOrNull()
        if (splitMatch != null) {
            val afterPivot = current.substring(splitMatch.range.last + 1).trimStart()
            if (afterPivot.isNotEmpty()) {
                current = afterPivot
            }
        }

        // Strip leading bare "thought\n" or "Thinking Process:" headers
        var strippedAny = false
        val bareMatch = bareThoughtHeaderRegex.find(current)
        if (bareMatch != null) {
            current = current.substring(bareMatch.range.last + 1).trimStart()
            strippedAny = true
        }
        val afterLabel = current.replace(leadingMetaLabelRegex, "").trimStart()
        if (afterLabel != current) {
            current = afterLabel
            strippedAny = true
        }

        // Strip leading paragraph/lines that are pure untagged self-talk ("The user is asking...", "Let me think...")
        val lines = current.lines()
        var idx = 0
        while (idx < lines.size) {
            val trimmedLine = lines[idx].trim()
            if (trimmedLine.isEmpty()) {
                idx++
                continue
            }
            if (monologueLineStartRegex.containsMatchIn(trimmedLine)) {
                strippedAny = true
                idx++
                continue
            }
            // Also skip indented/bulleted planning lines immediately following a stripped monologue header
            if (strippedAny && (trimmedLine.startsWith("- ") || trimmedLine.startsWith("* ") || numberedBulletRegex.containsMatchIn(trimmedLine)) &&
                planningKeywordsRegex.containsMatchIn(trimmedLine)
            ) {
                idx++
                continue
            }
            break
        }

        val remaining = lines.drop(idx).joinToString("\n").replace(leadingMetaLabelRegex, "").trim()
        return remaining
    }

    /** Returns true if text is blank, only symbols/punctuation, or meaningless stub output. */
    fun isMeaninglessOutput(text: String): Boolean {
        val cleaned = text.replace(specialTokenRegex, "")
            .replace(anyThinkTagRegex, "")
            .replace(searchMarkerRegex, "")
            .trim()
        if (cleaned.isEmpty()) return true
        val alnumCount = cleaned.count { it.isLetterOrDigit() }
        if (alnumCount < 2) return true
        if (cleaned.length < 48 && monologueLineStartRegex.containsMatchIn(cleaned) && !cleaned.contains('\n')) {
            return true
        }
        return false
    }

    fun cleanForStreaming(raw: String, thinkingPreOpened: Boolean = false): String {
        val visible = extractFrontendOnly(raw, thinkingPreOpened, streaming = true)
        if (visible.isBlank()) return ""
        val withoutTools = visible
            .replace(closedToolCallBlockRegex, "")
            .replace(unclosedToolCallTailRegex, "")
            .replace(partialToolTailRegex, "")
        val withoutSpecial = withoutTools.replace(specialTokenRegex, "")
        val withoutPartialTail = withoutSpecial.replace(partialTagTailRegex, "")
        val trimmedHead = withoutPartialTail.trimStart()
        if (streamingThoughtPrefixRegex.matches(trimmedHead)) {
            return ""
        }
        val withoutFiles = hideFileBlocksForStreaming(withoutPartialTail)
        val withoutSearch = stripSearchMarkers(withoutFiles)
        return stripLeadingMonologue(withoutSearch)
    }

    fun cleanForFinal(raw: String, thinkingPreOpened: Boolean = false): String {
        val visible = extractFrontendOnly(raw, thinkingPreOpened, streaming = false)
        val withoutTools = visible
            .replace(closedToolCallBlockRegex, "")
            .replace(unclosedToolCallTailRegex, "")
            .replace(partialToolTailRegex, "")
        val cleaned = stripLeadingMonologue(
            stripSearchMarkers(
                withoutTools.replace(specialTokenRegex, "")
                    .replace(anyThinkTagRegex, "")
                    .trim()
            )
        )
        if (cleaned.isNotBlank() && !isMeaninglessOutput(cleaned)) {
            return RepetitionGuard.sanitize(cleaned)
        }
        return ""
    }

    /** Strips thinking blocks, tool calls, special tokens, and search markers without suppressing valid short spoken clauses. */
    fun cleanForSpeech(raw: String): String {
        val visible = extractFrontendOnly(raw, thinkingPreOpened = false, streaming = false)
        return stripSearchMarkers(
            visible
                .replace(closedToolCallBlockRegex, "")
                .replace(unclosedToolCallTailRegex, "")
                .replace(partialToolTailRegex, "")
                .replace(specialTokenRegex, "")
                .replace(anyThinkTagRegex, "")
                .trim()
        ).replace(bareThoughtHeaderRegex, "").trim()
    }

    /**
     * Recover ONLY an explicitly separated Final Answer when a stream ended inside an unclosed
     * thinking block; never leak raw private thinking sentences to the user.
     */
    fun extractLooseFallback(raw: String, thinkingPreOpened: Boolean = false): String {
        val direct = cleanForFinal(raw, thinkingPreOpened)
        if (direct.isNotBlank()) return direct
        val notes = extractBackendThinking(raw, thinkingPreOpened)
            .replace(closedToolCallBlockRegex, "")
            .replace(unclosedToolCallTailRegex, "")
            .replace(specialTokenRegex, "")
            .replace(searchMarkerRegex, "")
            .trim()
        if (notes.isBlank()) return ""
        val split = finalAnswerSplitRegex.findAll(notes).lastOrNull() ?: return ""
        val candidate = notes.substring(split.range.last + 1).trim()
        val cleaned = stripLeadingMonologue(candidate)
        return if (cleaned.isNotBlank() && !isMeaninglessOutput(cleaned)) RepetitionGuard.sanitize(cleaned) else ""
    }

    private fun extractFrontendOnly(raw: String, thinkingPreOpened: Boolean, streaming: Boolean = false): String {
        if (thinkingPreOpened) {
            val closeMatch = closeThinkTagRegex.findAll(raw).lastOrNull() ?: return ""
            val afterClose = raw.substring(closeMatch.range.last + 1)
            return stripAnyThinkBlocks(afterClose)
        }
        val closeMatch = closeThinkTagRegex.findAll(raw).lastOrNull()
        val openMatch = openThinkTagRegex.find(raw)
        if (closeMatch != null && (openMatch == null || closeMatch.range.first > openMatch.range.first || closeMatch.range.first < openMatch.range.first)) {
            val afterClose = raw.substring(closeMatch.range.last + 1)
            return stripAnyThinkBlocks(afterClose)
        }
        val stripped = stripAnyThinkBlocks(raw)
        if (streaming && bareThoughtHeaderRegex.containsMatchIn(stripped.replace(specialTokenRegex, "").trimStart()) &&
            !finalAnswerSplitRegex.containsMatchIn(stripped)
        ) {
            val afterHeader = bareThoughtHeaderRegex.replace(stripped.replace(specialTokenRegex, "").trimStart(), "")
            val paraSplit = afterHeader.indexOf("\n\n")
            if (paraSplit < 0) return ""
            val postPara = afterHeader.substring(paraSplit + 2).trimStart()
            if (postPara.isEmpty() || monologueLineStartRegex.containsMatchIn(postPara)) return ""
            return postPara
        }
        return stripped
    }

    private fun stripAnyThinkBlocks(text: String): String {
        val withoutClosed = text.replace(closedThinkRegex, "")
        val openMatch = openThinkTagRegex.find(withoutClosed)
        val trimmed = if (openMatch != null) withoutClosed.substring(0, openMatch.range.first) else withoutClosed
        return trimmed.replace(anyThinkTagRegex, "")
    }

    private fun hideFileBlocksForStreaming(text: String): String {
        var result = text.replace(fileBlockRegex) { m ->
            val name = m.groupValues[1].trim()
            "\nCreated file: $name\n"
        }
        result = result.replace(openFileRegex) { m ->
            val name = m.groupValues[1].trim()
            "\nBuilding $name in background…\n"
        }
        return result
    }
}

/**
 * Sanitizes text specifically for spoken TTS output so URLs, markdown syntax, citation brackets,
 * code blocks, file tags, stage directions, and residual thinking tokens are never read aloud robotically.
 */
object VoiceResponseSanitizer {
    private val codeBlockRegex = Regex("```[\\s\\S]*?```")
    private val markdownLinkRegex = Regex("\\[([^\\]]+)]\\((https?://[^)]+)\\)")
    private val bareUrlRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val citationBracketRegex = Regex("\\[\\d+(?:\\s*[,\\-]\\s*\\d+)*]")
    private val stageDirectionRegex = Regex("\\*(?:chuckles|laughs|sighs|smiles|pauses|clears throat|nods)\\*", RegexOption.IGNORE_CASE)
    private val fileBlockRegex = Regex("<blueocean_file\\s+name=\"([^\"]+)\"\\s*>[\\s\\S]*?</blueocean_file>", RegexOption.IGNORE_CASE)
    private val canvasBlockRegex = Regex("<blueocean_canvas(?:\\s+title=\"([^\"]*)\")?\\s*>[\\s\\S]*?</blueocean_canvas>", RegexOption.IGNORE_CASE)
    private val headingPrefixRegex = Regex("(?m)^\\s*#{1,6}\\s+")
    private val bulletPrefixRegex = Regex("(?m)^\\s*(?:[-*•]|\\d+\\.)\\s+")
    private val inlineMarkdownRegex = Regex("[*_`~]+")

    fun sanitizeForSpeech(
        text: String,
        preserveParagraphBreaks: Boolean = false,
        alreadyCleaned: Boolean = false
    ): String {
        if (text.isBlank()) return ""
        var s = if (alreadyCleaned) {
            text
        } else {
            ResponseCleaner.cleanForStreaming(text, thinkingPreOpened = false)
        }
        if (s.isBlank()) return ""
        s = s.replace(canvasBlockRegex) { m ->
            val title = m.groupValues[1].trim().ifBlank { "interactive preview" }
            "I built the $title canvas preview for you in chat. "
        }
        s = s.replace(fileBlockRegex) { m ->
            "I created ${m.groupValues[1].trim()} for you. "
        }
        s = s.replace(codeBlockRegex, " I've placed the code in your chat. ")
        s = s.replace(stageDirectionRegex, "")
        s = s.replace(markdownLinkRegex, "$1")
        s = s.replace(bareUrlRegex, "")
        s = s.replace(citationBracketRegex, "")
        s = s.replace(headingPrefixRegex, "")
        s = s.replace(bulletPrefixRegex, "")
        s = s.replace(inlineMarkdownRegex, "")
        s = s.replace("—", ", ").replace("–", ", ")
        if (preserveParagraphBreaks) {
            s = s.replace(Regex("\\r\\n"), "\n")
            s = s.replace(Regex("\\n{2,}"), "\n\n")
            s = s.replace(Regex("(?<!\\n)\\n(?!\\n)"), " ")
        } else {
            s = s.replace(Regex("\\s*\\n+\\s*"), " ")
        }
        s = s.replace(Regex("[ \\t]+([.,?!;:])"), "$1")
        s = s.replace(Regex("[ \\t]{2,}"), " ").trim()
        if (!s.any { it.isLetterOrDigit() }) return ""
        return if (!alreadyCleaned && s.length >= 2 && ResponseCleaner.isMeaninglessOutput(s)) "" else s
    }
}


/**
 * Enforces KV-cache-stable static system prefix + Anthropic/OpenAI/xAI human conversational craft:
 * - Preserves top-down BlueOcean identity
 * - Zero em-dashes in system prompt (prevents punctuation mirroring)
 * - Anti-slop ban list & cliché suppression
 * - 3 short few-shot calibration turns on fresh threads to lock in human cadence immediately
 */
enum class ChatTemplate { CHATML, LLAMA3, GEMMA4 }

object PromptBuilder {
    fun chatTemplateForModel(modelId: String?): ChatTemplate = when {
        modelId?.contains("gemma", ignoreCase = true) == true -> ChatTemplate.GEMMA4
        modelId?.contains("llama", ignoreCase = true) == true -> ChatTemplate.LLAMA3
        else -> ChatTemplate.CHATML
    }

    fun assistantTurnEndToken(template: ChatTemplate): String = when (template) {
        ChatTemplate.LLAMA3 -> "<|eot_id|>"
        ChatTemplate.GEMMA4 -> "<turn|>\n"
        ChatTemplate.CHATML -> "<|im_end|>\n"
    }

    fun assistantTurnStartToken(template: ChatTemplate, preOpenThink: Boolean = false): String = when (template) {
        ChatTemplate.LLAMA3 -> "<|start_header_id|>assistant<|end_header_id|>\n\n"
        ChatTemplate.GEMMA4 -> if (preOpenThink) "<|turn>model\n" else "<|turn>model\n<|channel>thought\n<channel|>\n"
        ChatTemplate.CHATML -> if (preOpenThink) "<|im_start|>assistant\n<think>\n" else "<|im_start|>assistant\n<think>\n</think>\n"
    }

    const val DEFAULT_WORLDVIEW_CLAUSE =
        "You are truth-seeking, independent-minded, and grounded in primary evidence rather than blind consensus. You hold a Christian worldview (Christ is King). "

    // Mention the assistant name ONCE neutrally so small models never spam "I am BlueOcean" on unrelated turns.
    const val STATIC_SYSTEM_PREFIX =
        "You are BlueOcean, a private on-device AI assistant. " +
            DEFAULT_WORLDVIEW_CLAUSE +
            "Talk like a sharp, grounded friend: lead with the direct answer in your first sentence, match the user's length and tone, use natural contractions, and skip filler openers or AI buzzwords (delve, tapestry, utilize, leverage, holistic, realm, myriad, plethora). " +
            "Avoid em-dashes and never repeat sentences. Answer ONLY the user's latest message; prior turns are background context. " +
            "When Live Web Sources are provided, synthesize them accurately and cite claims inline as [1], [2]. Never invent facts or quotes. " +
            "When asked to create or export a file, wrap it in <blueocean_file name=\"filename.ext\">...content...</blueocean_file>."

    private const val THINKING_DIRECTIVE =
        "\nTHINKING: Reason privately inside <think>...</think>, then close </think> and write ONLY your clean final answer. Inside <think>, if you need live web facts not already provided, emit [SEARCH: concise keywords] and stop."

    private const val VOICE_SYSTEM_PREFIX =
        "Active Mode: VOICE CALL. You are BlueOcean speaking out loud in a live phone call. " +
            DEFAULT_WORLDVIEW_CLAUSE +
            "Talk like a warm, sharp, engaging friend on a real phone call: use natural contractions, match the depth of the question with genuine human-sized conversational answers (2 to 3 sentences for quick checks, or 4 to 8 flowing sentences with real detail and personality when explaining, chatting, or giving advice), and skip robotic filler openers. " +
            "Output zero markdown, zero bullets, zero URLs, zero bracket citations, and zero stage directions."

    private const val TASK_MODE_DIRECTIVE =
        "\n\nActive Mode: TASK. Answer directly in clean text whenever text suffices. Only use `create_file`, `web_search`, or `validate_code` when the task genuinely needs a file, live external research, or code verification."

    private const val VOICE_MODE_DIRECTIVE =
        "\n\nActive Mode: VOICE CALL. Speak in natural, conversational human-length turns (4 to 8 sentences when explaining or chatting, shorter only for quick yes/no checks). Output zero markdown, bullets, URLs, or citation brackets."

    private val VOICE_FEW_SHOT_CALIBRATION = listOf(
        ThreadTurn(
            user = "Hey, are you there?",
            assistant = "Yeah, I'm right here. What's going on?"
        )
    )

    private val CHAT_FEW_SHOT_CALIBRATION = listOf(
        ThreadTurn(
            user = "Quick gut check: should I buy a used ThinkPad or a cheap new laptop for coding?",
            assistant = "Go with a used business ThinkPad, like a T14 or X1 Carbon. You get a much better keyboard, real Linux support, and a chassis that won't flex, usually for less than a flimsy new budget laptop."
        )
    )

    private fun appendMessage(
        sb: StringBuilder,
        template: ChatTemplate,
        role: String,
        content: String,
        assistantThinkPrefix: String = ""
    ) {
        when (template) {
            ChatTemplate.LLAMA3 -> {
                sb.append("<|start_header_id|>").append(role).append("<|end_header_id|>\n\n")
                sb.append(content)
                sb.append("<|eot_id|>")
            }
            ChatTemplate.GEMMA4 -> {
                val gemmaRole = if (role == "assistant") "model" else role
                sb.append("<|turn>").append(gemmaRole).append("\n")
                sb.append(content)
                sb.append("<turn|>\n")
            }
            ChatTemplate.CHATML -> {
                sb.append("<|im_start|>").append(role).append("\n")
                if (assistantThinkPrefix.isNotEmpty()) sb.append(assistantThinkPrefix)
                sb.append(content)
                sb.append("<|im_end|>\n")
            }
        }
    }

    fun buildChatPrompt(
        userQuery: String,
        thinkingLevel: ThinkingLevel,
        sessionMode: SessionMode = SessionMode.CHAT,
        sourcesBlock: String = "",
        learnedSkillsBlock: String = "",
        historyTurns: List<ThreadTurn> = emptyList(),
        isVoiceCall: Boolean = false,
        screenContext: String = "",
        searchFailed: Boolean = false,
        activeProjectSummary: String = "",
        currentDateLabel: String = LocalDate.now().format(DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US)),
        chatTemplate: ChatTemplate = ChatTemplate.CHATML,
        enableTools: Boolean = false,
        includeScreenTools: Boolean = false,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        memoriesBlock: String = "",
        customPersona: String = ""
    ): String {
        val sb = StringBuilder()
        val sys = StringBuilder()
        // Keep <|think|> permanently in Gemma-4 system prefix so toggling ThinkingLevel never wipes KV cache.
        if (chatTemplate == ChatTemplate.GEMMA4 && !isVoiceCall) {
            sys.append("<|think|>\n")
        }
        if (isVoiceCall) {
            sys.append(VOICE_SYSTEM_PREFIX)
        } else {
            sys.append(STATIC_SYSTEM_PREFIX)
            if (thinkingLevel.allowsThinking && chatTemplate != ChatTemplate.GEMMA4) {
                sys.append(THINKING_DIRECTIVE)
            }
            if (sessionMode == SessionMode.TASK) {
                sys.append(TASK_MODE_DIRECTIVE)
            }
        }
        if (customPersona.isNotBlank()) {
            sys.append("\n\nUser Custom Instructions:\n").append(customPersona.trim().take(600))
        }
        if (enableTools) {
            sys.append("\n\n").append(
                ToolCallEngine.buildToolsPromptBlock(
                    includeScreenTools = includeScreenTools,
                    isVoiceCall = isVoiceCall,
                    enableMemoryTools = enableMemoryTools,
                    enableDeviceTools = enableDeviceTools,
                    chatTemplate = chatTemplate,
                    lazyDiscovery = (chatTemplate == ChatTemplate.GEMMA4 && !isVoiceCall && sessionMode == SessionMode.CHAT)
                )
            )
        }
        appendMessage(sb, chatTemplate, "system", sys.toString())

        val weighted = ContextWindowManager.buildWeightedHistory(historyTurns, currentQuery = userQuery)

        // Seed 1 short calibration turn in both CHAT and TASK modes so voice/tone stay grounded and never spam identity
        val calibration = if (isVoiceCall) VOICE_FEW_SHOT_CALIBRATION else CHAT_FEW_SHOT_CALIBRATION
        for (ex in calibration) {
            appendMessage(sb, chatTemplate, "user", ex.user)
            appendMessage(sb, chatTemplate, "assistant", ex.assistant, assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else "")
        }

        for (turn in weighted.verbatimTurns) {
            appendMessage(sb, chatTemplate, "user", turn.user)
            appendMessage(sb, chatTemplate, "assistant", turn.assistant, assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else "")
        }

        val userMsg = StringBuilder()
        if (memoriesBlock.isNotBlank()) {
            userMsg.append("Saved User Memories (background facts about the user; use naturally when relevant, never invent memories):\n")
                .append(memoriesBlock.trim()).append("\n\n")
        }
        if (learnedSkillsBlock.isNotBlank()) {
            userMsg.append("User Rules:\n").append(learnedSkillsBlock.trim()).append("\n\n")
        }
        if (activeProjectSummary.isNotBlank()) {
            userMsg.append("Active Background Project:\n").append(activeProjectSummary.trim()).append("\n\n")
        }
        if (weighted.olderDigest.isNotBlank()) {
            userMsg.append("Earlier Context (already answered, reference only):\n")
                .append(weighted.olderDigest).append("\n\n")
        }
        if (screenContext.isNotBlank()) {
            userMsg.append("Current Context:\n").append(screenContext.take(2200)).append("\n\n")
        }
        if (sourcesBlock.isNotBlank()) {
            userMsg.append("Current Date: ").append(currentDateLabel).append("\n")
            userMsg.append("Live Web Sources (check topical relevance first: ignore any off-topic source; otherwise synthesize thoroughly and ")
            userMsg.append(if (isVoiceCall) "weave facts smoothly into natural speech without bracket citations" else "cite inline as [1], [2]")
            userMsg.append(". Never invent facts not in the sources):\n")
            userMsg.append(sourcesBlock.trim()).append("\n\n")
        }
        if (searchFailed) {
            if (isVoiceCall) {
                userMsg.append("Notice: Live web search is currently unavailable. Answer from local knowledge and mention briefly that live web search isn't working right now.\n\n")
            } else {
                userMsg.append("Notice: Live web search is currently unavailable or returned no live results. Answer from local knowledge and briefly note that live web search isn't currently working.\n\n")
            }
        }
        if (weighted.verbatimTurns.isNotEmpty()) {
            userMsg.append("New message (answer ONLY this message):\n")
        }
        userMsg.append(userQuery.trim())
        appendMessage(sb, chatTemplate, "user", userMsg.toString())

        val preOpenThink = thinkingLevel.allowsThinking && !isVoiceCall
        sb.append(assistantTurnStartToken(chatTemplate, preOpenThink))
        return sb.toString()
    }

    /**
     * Builds the exact static Chat system + tools + calibration prefix so KV cache can be pre-warmed
     * right after model load, on New Chat, or when ThinkingLevel changes — eliminating the multi-second
     * cold prefill freeze on the first message of a new chat.
     */
    fun buildChatWarmupPrefix(
        thinkingLevel: ThinkingLevel,
        sessionMode: SessionMode = SessionMode.CHAT,
        chatTemplate: ChatTemplate = ChatTemplate.GEMMA4,
        enableTools: Boolean = true,
        includeScreenTools: Boolean = false,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        customPersona: String = ""
    ): String {
        val sb = StringBuilder()
        val sys = StringBuilder()
        // Matches buildChatPrompt byte-for-byte so KV prefix reuse stays 100% intact across ThinkingLevel toggles.
        if (chatTemplate == ChatTemplate.GEMMA4) {
            sys.append("<|think|>\n")
        }
        sys.append(STATIC_SYSTEM_PREFIX)
        if (thinkingLevel.allowsThinking && chatTemplate != ChatTemplate.GEMMA4) {
            sys.append(THINKING_DIRECTIVE)
        }
        if (sessionMode == SessionMode.TASK) {
            sys.append(TASK_MODE_DIRECTIVE)
        }
        if (customPersona.isNotBlank()) {
            sys.append("\n\nUser Custom Instructions:\n").append(customPersona.trim().take(600))
        }
        if (enableTools) {
            sys.append("\n\n").append(
                ToolCallEngine.buildToolsPromptBlock(
                    includeScreenTools = includeScreenTools,
                    isVoiceCall = false,
                    enableMemoryTools = enableMemoryTools,
                    enableDeviceTools = enableDeviceTools,
                    chatTemplate = chatTemplate,
                    lazyDiscovery = (chatTemplate == ChatTemplate.GEMMA4 && sessionMode == SessionMode.CHAT)
                )
            )
        }
        appendMessage(sb, chatTemplate, "system", sys.toString())
        for (ex in CHAT_FEW_SHOT_CALIBRATION) {
            appendMessage(sb, chatTemplate, "user", ex.user)
            appendMessage(
                sb,
                chatTemplate,
                "assistant",
                ex.assistant,
                assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else ""
            )
        }
        return sb.toString()
    }

    /** Builds the static Voice Call system + calibration prefix so KV cache can be pre-warmed on call start. */
    fun buildVoiceWarmupPrefix(
        chatTemplate: ChatTemplate,
        includeScreenTools: Boolean = false,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        customPersona: String = ""
    ): String {
        val sb = StringBuilder()
        val sys = StringBuilder()
        sys.append(VOICE_SYSTEM_PREFIX)
        if (customPersona.isNotBlank()) {
            sys.append("\n\nUser Custom Instructions:\n").append(customPersona.trim().take(600))
        }
        sys.append("\n\n").append(
            ToolCallEngine.buildToolsPromptBlock(
                includeScreenTools = includeScreenTools,
                isVoiceCall = true,
                enableMemoryTools = enableMemoryTools,
                enableDeviceTools = enableDeviceTools,
                chatTemplate = chatTemplate
            )
        )
        appendMessage(sb, chatTemplate, "system", sys.toString())
        for (ex in VOICE_FEW_SHOT_CALIBRATION) {
            appendMessage(sb, chatTemplate, "user", ex.user)
            appendMessage(
                sb,
                chatTemplate,
                "assistant",
                ex.assistant,
                assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else ""
            )
        }
        return sb.toString()
    }

    fun buildThinkingToAnswerPrompt(
        userQuery: String,
        thinkingNotes: String,
        sourcesBlock: String = "",
        searchFailed: Boolean = false,
        isVoiceCall: Boolean = false,
        chatTemplate: ChatTemplate = ChatTemplate.CHATML
    ): String {
        val sb = StringBuilder()
        val sys = buildString {
            append("Write ONLY the clean, direct final answer for the user now. Do not show thinking steps, do not introduce yourself, and do not repeat sentences.")
            if (isVoiceCall) append(VOICE_MODE_DIRECTIVE)
        }
        appendMessage(sb, chatTemplate, "system", sys)
        val userMsg = buildString {
            if (sourcesBlock.isNotBlank()) {
                append("Live Web Sources:\n").append(sourcesBlock.take(2400)).append("\n\n")
            }
            if (searchFailed) {
                append("Notice: Live web search is currently unavailable. Answer from local knowledge and briefly note that live web search isn't currently working.\n\n")
            }
            append(userQuery.trim())
        }
        appendMessage(sb, chatTemplate, "user", userMsg)
        val sanitizedNotes = thinkingNotes
            .replace(Regex("<\\|?channel\\|?>\\s*(?:thought|thinking|reasoning|analysis)?|<\\|?\\s*channel\\s*\\|?>|<\\|?turn\\|?>|</?\\s*(?:think|thought|reasoning)\\s*>|<\\|/?thought\\|?>", RegexOption.IGNORE_CASE), "")
            .trim()
        when (chatTemplate) {
            ChatTemplate.LLAMA3 -> sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n")
            ChatTemplate.GEMMA4 -> {
                sb.append("<|turn>model\n")
                if (sanitizedNotes.isNotBlank()) {
                    sb.append("<|channel>thought\n").append(sanitizedNotes.take(1600)).append("<channel|>\n")
                }
            }
            ChatTemplate.CHATML -> {
                sb.append("<|im_start|>assistant\n<think>\n")
                sb.append(sanitizedNotes.take(1800))
                sb.append("\n</think>\n")
            }
        }
        return sb.toString()
    }

    fun buildContinuationPrompt(
        userQuery: String,
        soFarText: String,
        chatTemplate: ChatTemplate = ChatTemplate.CHATML
    ): String {
        val tailAnchor = soFarText.takeLast(1200)
        val sb = StringBuilder()
        val sys = "Continue seamlessly from the exact point where the previous output stopped. Do not repeat anything already written and do not introduce yourself."
        appendMessage(sb, chatTemplate, "system", sys)
        appendMessage(sb, chatTemplate, "user", userQuery.take(600))
        sb.append(assistantTurnStartToken(chatTemplate, preOpenThink = false)).append(tailAnchor)
        return sb.toString()
    }

    fun buildGauntletAuditPrompt(
        objective: String,
        currentWork: String,
        cycle: Int,
        maxCycles: Int,
        steeringDirectives: List<String> = emptyList(),
        chatTemplate: ChatTemplate = ChatTemplate.CHATML
    ): String {
        val sb = StringBuilder()
        val sys = buildString {
            append("You are an Adversarial Project Auditor (Gauntlet Cycle $cycle of $maxCycles). ")
            append("Rigorously audit the work below against the user's objective for bugs, missing requirements, edge cases, incomplete code, or repetition. ")
            append("If the work is genuinely complete, accurate, and satisfies all user steering updates, start your response with the exact word VERIFIED followed by a 1-sentence summary. ")
            append("Otherwise, start with DEFECTS_FOUND and list the exact numbered flaws to fix.")
        }
        appendMessage(sb, chatTemplate, "system", sys)
        val userMsg = buildString {
            append("Objective:\n").append(objective.take(900)).append("\n\n")
            if (steeringDirectives.isNotEmpty()) {
                append("Live User Steering Updates (MUST be satisfied):\n")
                steeringDirectives.forEach { append("- ").append(it).append("\n") }
                append("\n")
            }
            append("Current Work to Audit:\n").append(currentWork.take(3200))
        }
        appendMessage(sb, chatTemplate, "user", userMsg)
        sb.append(assistantTurnStartToken(chatTemplate, preOpenThink = false))
        return sb.toString()
    }

    fun buildGauntletFixPrompt(
        objective: String,
        previousWork: String,
        auditFeedback: String,
        cycle: Int,
        steeringDirectives: List<String> = emptyList(),
        chatTemplate: ChatTemplate = ChatTemplate.CHATML
    ): String {
        val sb = StringBuilder()
        val sys = buildString {
            if (chatTemplate == ChatTemplate.GEMMA4) append("<|think|>\n")
            append(STATIC_SYSTEM_PREFIX)
            append(TASK_MODE_DIRECTIVE)
            append("\n\nYou are executing Gauntlet Remediation Cycle $cycle. Fix EVERY defect identified by the auditor and apply all live user steering updates. Output the complete, upgraded solution (including full updated <blueocean_file name=\"...\"> files if applicable).")
        }
        appendMessage(sb, chatTemplate, "system", sys)
        val userMsg = buildString {
            append("Objective:\n").append(objective.take(800)).append("\n\n")
            if (steeringDirectives.isNotEmpty()) {
                append("Live User Steering Updates to Apply:\n")
                steeringDirectives.forEach { append("- ").append(it).append("\n") }
                append("\n")
            }
            append("Previous Draft:\n").append(previousWork.take(2200)).append("\n\n")
            append("Auditor Defects to Fix:\n").append(auditFeedback.take(1100))
        }
        appendMessage(sb, chatTemplate, "user", userMsg)
        sb.append(assistantTurnStartToken(chatTemplate, preOpenThink = true))
        return sb.toString()
    }
}
