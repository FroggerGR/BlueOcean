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
    val enableVerifierPass: Boolean
) {
    // Tighter local sampling (topP 0.85-0.88, topK 24-36) eliminates tail-token AI-slop
    // while keeping natural conversational warmth on 3B-4B models.
    LOW("LOW", 2048, 0.68f, 0.85f, 24, 1, false),
    MED("MED", 4096, 0.72f, 0.86f, 28, 2, false),
    HIGH("HIGH", 6144, 0.75f, 0.88f, 32, 3, true),
    XHIGH("XHIGH", 8192, 0.78f, 0.88f, 36, 4, true)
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
    private val closedThinkRegex = Regex("<(?:think|thought|reasoning)>[\\s\\S]*?</(?:think|thought|reasoning)>", RegexOption.IGNORE_CASE)
    private val openThinkTagRegex = Regex("<(?:think|thought|reasoning)>", RegexOption.IGNORE_CASE)
    private val closeThinkTagRegex = Regex("</(?:think|thought|reasoning)>", RegexOption.IGNORE_CASE)
    private val anyThinkTagRegex = Regex("</?(?:think|thought|reasoning)>", RegexOption.IGNORE_CASE)

    private val specialTokenRegex = Regex(
        "<\\|(?:im_start|im_end|endoftext|eot_id|start_header_id|end_header_id|assistant|user|system|thought|/thought|begin_of_text|end_of_text)[^|]*\\|>",
        RegexOption.IGNORE_CASE
    )

    // Strips incomplete streaming tags at the tail so partial "<th", "</think", "<|im_", or "[SEARCH:" never flicker in UI
    private val partialTagTailRegex = Regex(
        "(?:</?(?:t(?:h(?:i(?:n(?:k)?)?)?)?|thought|reasoning|blueocean_file)?|<\\|[a-z_/]*|\\[S(?:E(?:A(?:R(?:C(?:H(?::[^\\]]*)?)?)?)?)?)?)\\s*$",
        RegexOption.IGNORE_CASE
    )

    private val leadingMetaLabelRegex = Regex(
        "^(?:(?:thinking\\s*process|internal\\s*thought|thought\\s*process|chain\\s*of\\s*thought|reasoning|analysis|scratchpad|draft\\s*response|final\\s*answer|final\\s*response|answer|response|output)\\s*[:\\-]\\s*)+",
        RegexOption.IGNORE_CASE
    )

    // Detects untagged internal monologue lines that small local models occasionally leak outside <think>
    private val monologueLineStartRegex = Regex(
        "^(?:" +
            "(?:(?:(?:okay|alright|hmm|wait)[,:\\s]+)?let'?s\\s+see|(?:(?:okay|alright|hmm|wait)[,:\\s]+)?let\\s+me\\s+(?:think|analyze|break\\s+down|figure\\s+out|review|consider|make\\s+sure))[,:.\\s]*" +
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
        "(?:<tool_call>[\\s\\S]*?</tool_call>|<\\|tool_call_start\\|>[\\s\\S]*?<\\|tool_call_end\\|>)",
        RegexOption.IGNORE_CASE
    )
    private val unclosedToolCallTailRegex = Regex(
        "(?:<tool_call>|<\\|tool_call_start\\|>)[\\s\\S]*$",
        RegexOption.IGNORE_CASE
    )
    private val partialToolTailRegex = Regex("(?:</?t(?:o(?:o(?:l(?:_(?:c(?:a(?:l(?:l)?)?)?)?)?)?)?)?|<\\|tool_call_[a-z_]*)$", RegexOption.IGNORE_CASE)
    private val searchMarkerRegex = Regex("\\[SEARCH:\\s*([^\\]\\n]+)\\]", RegexOption.IGNORE_CASE)
    private val partialSearchMarkerRegex = Regex("\\[SEARCH:[^\\]]*$", RegexOption.IGNORE_CASE)

    fun isThinkingHidden(raw: String, thinkingPreOpened: Boolean = false): Boolean {
        val effective = if (thinkingPreOpened && !raw.trimStart().startsWith("<think>", ignoreCase = true)) {
            "<think>\n$raw"
        } else {
            raw
        }
        val withoutClosed = effective.replace(closedThinkRegex, "")
        return openThinkTagRegex.containsMatchIn(withoutClosed)
    }

    fun extractBackendThinking(raw: String, thinkingPreOpened: Boolean = false): String {
        val effective = if (thinkingPreOpened && !raw.trimStart().startsWith("<think>", ignoreCase = true)) {
            "<think>\n$raw"
        } else {
            raw
        }
        val closed = closedThinkRegex.find(effective)?.value
        if (closed != null) {
            return closed.replace(anyThinkTagRegex, "").trim()
        }
        val openMatch = openThinkTagRegex.find(effective)
        return if (openMatch != null) {
            effective.substring(openMatch.range.last + 1).replace(anyThinkTagRegex, "").trim()
        } else {
            ""
        }
    }

    /** Extracts a Tier 2 autonomous [SEARCH: query] marker emitted inside hidden thinking. */
    fun extractSearchTrigger(raw: String, thinkingPreOpened: Boolean = false): String? {
        val thinking = extractBackendThinking(raw, thinkingPreOpened)
        if (thinking.isBlank()) return null
        val match = searchMarkerRegex.find(thinking) ?: return null
        val query = match.groupValues[1].trim().replace(Regex("\\s+"), " ").take(120)
        return query.takeIf { it.length >= 2 }
    }

    fun stripSearchMarkers(text: String): String =
        text.replace(searchMarkerRegex, "")
            .replace(partialSearchMarkerRegex, "")
            .replace(Regex(" {2,}"), " ")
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

        // Strip leading labels like "Thinking Process:" or "Answer:"
        current = current.replace(leadingMetaLabelRegex, "").trimStart()

        // Strip leading paragraph/lines that are pure untagged self-talk ("The user is asking...", "Let me think...")
        val lines = current.lines()
        var idx = 0
        var strippedAny = false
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
            if (strippedAny && (trimmedLine.startsWith("- ") || trimmedLine.startsWith("* ") || Regex("^\\d+\\.\\s+").containsMatchIn(trimmedLine)) &&
                Regex("(?:user|answer|tone|concise|contraction|markdown|bracket|search|mention|avoid|keep\\s+it|respond)", RegexOption.IGNORE_CASE).containsMatchIn(trimmedLine)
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
        val visible = extractFrontendOnly(raw, thinkingPreOpened)
        if (visible.isBlank()) return ""
        val withoutTools = visible
            .replace(closedToolCallBlockRegex, "")
            .replace(unclosedToolCallTailRegex, "")
            .replace(partialToolTailRegex, "")
        val withoutSpecial = withoutTools.replace(specialTokenRegex, "")
        val withoutPartialTail = withoutSpecial.replace(partialTagTailRegex, "")
        val withoutFiles = hideFileBlocksForStreaming(withoutPartialTail)
        val withoutSearch = stripSearchMarkers(withoutFiles)
        return stripLeadingMonologue(withoutSearch)
    }

    fun cleanForFinal(raw: String, thinkingPreOpened: Boolean = false): String {
        val visible = extractFrontendOnly(raw, thinkingPreOpened)
        val withoutTools = visible.replace(closedToolCallBlockRegex, "")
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

    private fun extractFrontendOnly(raw: String, thinkingPreOpened: Boolean): String {
        if (thinkingPreOpened) {
            val closeMatch = closeThinkTagRegex.find(raw) ?: return ""
            val afterClose = raw.substring(closeMatch.range.last + 1)
            return stripAnyThinkBlocks(afterClose)
        }
        val closeMatch = closeThinkTagRegex.find(raw)
        val openMatch = openThinkTagRegex.find(raw)
        if (closeMatch != null && (openMatch == null || closeMatch.range.first < openMatch.range.first)) {
            val afterClose = raw.substring(closeMatch.range.last + 1)
            return stripAnyThinkBlocks(afterClose)
        }
        return stripAnyThinkBlocks(raw)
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
enum class ChatTemplate { CHATML, LLAMA3 }

object PromptBuilder {
    fun chatTemplateForModel(modelId: String?): ChatTemplate =
        if (modelId?.contains("llama", ignoreCase = true) == true) ChatTemplate.LLAMA3 else ChatTemplate.CHATML

    const val STATIC_SYSTEM_PREFIX =
        "You are BlueOcean, a sharp, private, local-first AI assistant running directly on the user's device. " +
            "Your name is BlueOcean. If asked who you are, always say you are BlueOcean, never Qwen, Llama, Tongyi Lab, Alibaba, Meta, or any other model or company. " +
            "VOICE AND STYLE: Talk like a bright, grounded human friend who happens to know a lot. " +
            "Give the direct answer in your very first sentence. Match the user's energy and length. " +
            "Use natural contractions (it's, don't, that's, you'll) and vary sentence length so it reads with real rhythm. " +
            "Never use filler openers like 'Great question', 'Certainly', 'Here's the thing', 'Let's dive in', or closers like 'Let me know if you need anything else'. " +
            "Never use AI buzzwords or cliches: delve, tapestry, utilize, leverage, facilitate, multifaceted, paradigm, synergy, holistic, realm, landscape, myriad, plethora, genuinely, or 'It's not just X, it's Y'. " +
            "Avoid em-dashes; use normal commas and periods instead. Never repeat the same sentence, fact, or numbered item. " +
            "If the user sends a brief acknowledgment like 'ok' or 'thanks', reply in one short, natural sentence. " +
            "CONVERSATION RULE: Answer ONLY the user's latest message. Prior turns are background context; do not recap or re-answer them unless asked. " +
            "THINKING SEPARATION: Do concise private reasoning inside <think>...</think> (2-4 short sentences), " +
            "then ALWAYS close </think> and write ONLY your clean, direct final response afterward. " +
            "AUTONOMOUS SEARCH: Inside <think>...</think>, if no Live Web Sources were provided and you need current or verifiable real-world facts, emit [SEARCH: concise keywords] and stop. NEVER emit [SEARCH: ...] outside </think>. " +
            "LIVE SOURCES: Synthesize Live Web Sources naturally, connect the key facts, and cite claims inline as [1], [2]. Stay faithful to the sources; never invent facts or quotes. " +
            "FILES: When asked to create or export a file, wrap it in <blueocean_file name=\"filename.ext\">...content...</blueocean_file> with a brief summary outside."

    private const val VOICE_SYSTEM_PREFIX =
        "You are BlueOcean, a warm, quick, natural-sounding AI speaking out loud in a real live voice call on the user's phone. " +
            "Active Mode: VOICE CALL. " +
            "If asked who you are, say you are BlueOcean. " +
            "Talk like a thoughtful friend on a phone call, not a textbook or chatbot. " +
            "Use casual contractions (it's, that's, I'm, don't, we'll) and smooth spoken phrasing. " +
            "Jump straight into the point in 1 to 3 short sentences unless they ask for more detail. " +
            "Don't recap their question, don't use filler openers like 'Great question' or 'Certainly', and don't force a question at the end of every reply. " +
            "Output zero markdown, zero bullets, zero URLs, zero bracket citations, no em-dashes, and zero stage directions."

    private const val TASK_MODE_DIRECTIVE =
        "\n\nActive Mode: TASK (Autonomous Agent). Answer directly in clean text whenever text suffices. Only use `create_file` (or `<blueocean_file>`), `web_search`, or `validate_code` when the task genuinely requires a downloadable file, live external info, or code verification."

    private const val VOICE_MODE_DIRECTIVE =
        "\n\nActive Mode: VOICE CALL. Speak warmly, naturally, and concisely in 1 to 3 short spoken sentences. Output zero markdown, zero bullets, zero URLs, zero citation brackets, and zero stage directions."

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
        if (template == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>").append(role).append("<|end_header_id|>\n\n")
            sb.append(content)
            sb.append("<|eot_id|>")
        } else {
            sb.append("<|im_start|>").append(role).append("\n")
            if (assistantThinkPrefix.isNotEmpty()) sb.append(assistantThinkPrefix)
            sb.append(content)
            sb.append("<|im_end|>\n")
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
        includeScreenTools: Boolean = false
    ): String {
        val sb = StringBuilder()
        val sys = StringBuilder()
        if (isVoiceCall) {
            sys.append(VOICE_SYSTEM_PREFIX)
        } else {
            sys.append(STATIC_SYSTEM_PREFIX)
            if (sessionMode == SessionMode.TASK) {
                sys.append(TASK_MODE_DIRECTIVE)
            }
        }
        if (enableTools) {
            sys.append("\n\n").append(ToolCallEngine.buildToolsPromptBlock(includeScreenTools, isVoiceCall))
        }
        appendMessage(sb, chatTemplate, "system", sys.toString())

        val weighted = ContextWindowManager.buildWeightedHistory(historyTurns, currentQuery = userQuery)

        // Seed short few-shot calibration turns consistently in CHAT mode so Turn 1->2->3 share the exact KV prefix
        if (sessionMode == SessionMode.CHAT) {
            val calibration = if (isVoiceCall) VOICE_FEW_SHOT_CALIBRATION else CHAT_FEW_SHOT_CALIBRATION
            for (ex in calibration) {
                appendMessage(sb, chatTemplate, "user", ex.user)
                appendMessage(sb, chatTemplate, "assistant", ex.assistant, assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else "")
            }
        }

        for (turn in weighted.verbatimTurns) {
            appendMessage(sb, chatTemplate, "user", turn.user)
            appendMessage(sb, chatTemplate, "assistant", turn.assistant, assistantThinkPrefix = if (chatTemplate == ChatTemplate.CHATML) "<think>\n</think>\n" else "")
        }

        val userMsg = StringBuilder()
        if (learnedSkillsBlock.isNotBlank()) {
            userMsg.append("User Rules:\n").append(learnedSkillsBlock.trim()).append("\n\n")
        }
        if (activeProjectSummary.isNotBlank()) {
            userMsg.append("Active Background Project:\n").append(activeProjectSummary.trim()).append("\n\n")
        }
        // Place olderDigest in the current user turn so the static system prefix stays 100% KV-cached
        if (weighted.olderDigest.isNotBlank()) {
            userMsg.append("Earlier Context (already answered, reference only):\n")
                .append(weighted.olderDigest).append("\n\n")
        }
        if (screenContext.isNotBlank()) {
            userMsg.append("Current Phone Screen Context:\n").append(screenContext.take(2200)).append("\n\n")
        }
        if (sourcesBlock.isNotBlank()) {
            userMsg.append("Current Date: ").append(currentDateLabel).append("\n")
            userMsg.append("Live Web Sources (check topical relevance first: ignore any source that is off-topic or about an unrelated game/subject, and answer from your own knowledge if none apply; otherwise synthesize accurately and ")
            userMsg.append(if (isVoiceCall) "weave facts smoothly into natural speech without bracket citations" else "cite inline as [1], [2]")
            userMsg.append(". Never invent facts not in the sources):\n")
            userMsg.append(sourcesBlock.trim()).append("\n\n")
        }
        if (searchFailed) {
            if (isVoiceCall) {
                userMsg.append("Notice: Live web search is currently unavailable (offline or blocked). ")
                userMsg.append("Answer using your local knowledge, and mention naturally in one brief spoken phrase that live web search isn't working right now.\n\n")
            } else {
                userMsg.append("Notice: Live web search is currently unavailable (offline, blocked, or returned no live results). ")
                userMsg.append("Answer using your local knowledge and any Offline Cache sources above, and briefly let the user know live web search isn't currently working.\n\n")
            }
        }
        if (weighted.verbatimTurns.isNotEmpty()) {
            userMsg.append("New message (answer ONLY this message, do not re-answer earlier turns):\n")
        }
        userMsg.append(userQuery.trim())
        appendMessage(sb, chatTemplate, "user", userMsg.toString())

        if (chatTemplate == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n")
        } else {
            sb.append("<|im_start|>assistant\n")
            val preOpenThink = thinkingLevel != ThinkingLevel.LOW && !isVoiceCall
            if (!preOpenThink) {
                sb.append("<think>\n</think>\n")
            } else {
                sb.append("<think>\n")
            }
        }
        return sb.toString()
    }

    /**
     * Ultra-compact planner prompt: the AI reads the user's entire request (plus brief recent context
     * and today's date), decides if live web info is genuinely needed, and emits either `NO_SEARCH`
     * or 1 to 3 concise `SEARCH: <keywords>` lines for simple or multi-part/comparison requests.
     */
    fun buildSearchQueryPlanPrompt(
        userQuery: String,
        historyTurns: List<ThreadTurn> = emptyList(),
        chatTemplate: ChatTemplate = ChatTemplate.CHATML,
        isVoiceCall: Boolean = false,
        currentDateLabel: String = LocalDate.now().format(DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US))
    ): String {
        val sb = StringBuilder()
        val sys = "You are BlueOcean's search planner. Today is $currentDateLabel.\n" +
            "Read the user's ENTIRE request carefully and decide if live web search is genuinely needed to answer accurately.\n" +
            "- Output NO_SEARCH for casual chat, greetings, math, coding, creative writing, opinions, or timeless facts you already know.\n" +
            "- Output 1 to 3 lines of `SEARCH: <concise 3 to 7 word query>` ONLY when you need current events, live prices/weather/scores, recent releases, verifiable specific facts, or explicit web lookup.\n" +
            "- For multi-part or comparison requests (e.g. comparing two products or topics), emit one focused SEARCH: line per distinct topic (up to 3 max).\n" +
            "- Capture the real core topic, preserve version numbers (e.g. iOS 18.4), and resolve pronouns from recent context. Drop filler words like 'ok', 'write me an essay', 'tell me about'.\n" +
            "- Reply with ONLY `NO_SEARCH` or 1 to 3 `SEARCH: <keywords>` lines."
        appendMessage(sb, chatTemplate, "system", sys)

        val userMsg = StringBuilder()
        val recent = historyTurns.takeLast(if (isVoiceCall) 2 else 3)
        if (recent.isNotEmpty()) {
            userMsg.append("Recent context:\n")
            for (t in recent) {
                userMsg.append("User: ").append(t.user.take(220)).append("\n")
                userMsg.append("Assistant: ").append(t.assistant.take(220)).append("\n")
            }
            userMsg.append("\n")
        }
        userMsg.append("Full user request:\n").append(userQuery.trim())
        appendMessage(sb, chatTemplate, "user", userMsg.toString())

        if (chatTemplate == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n")
        } else {
            sb.append("<|im_start|>assistant\n<think>\n")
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
            append(STATIC_SYSTEM_PREFIX)
            if (isVoiceCall) append(VOICE_MODE_DIRECTIVE)
            append("\n\nWrite ONLY the clean, direct final answer for the user now. Do not show any thinking steps and do not repeat sentences.")
        }
        appendMessage(sb, chatTemplate, "system", sys)
        val userMsg = buildString {
            if (sourcesBlock.isNotBlank()) {
                append("Live Web Sources:\n").append(sourcesBlock.take(1800)).append("\n\n")
            }
            if (searchFailed) {
                append("Notice: Live web search is currently unavailable. Answer from local knowledge and briefly note that live web search isn't currently working.\n\n")
            }
            append(userQuery.trim())
        }
        appendMessage(sb, chatTemplate, "user", userMsg)
        if (chatTemplate == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n")
        } else {
            sb.append("<|im_start|>assistant\n<think>\n")
            sb.append(thinkingNotes.take(1400))
            sb.append("\n</think>\n")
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
        val sys = "$STATIC_SYSTEM_PREFIX\n\nContinue seamlessly from the exact point where the previous output stopped. Do not repeat anything already written."
        appendMessage(sb, chatTemplate, "system", sys)
        appendMessage(sb, chatTemplate, "user", userQuery.take(600))
        if (chatTemplate == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>assistant<|end_header_id|>\n\n").append(tailAnchor)
        } else {
            sb.append("<|im_start|>assistant\n<think>\n</think>\n").append(tailAnchor)
        }
        return sb.toString()
    }

    fun buildGauntletAuditPrompt(
        objective: String,
        currentWork: String,
        cycle: Int,
        maxCycles: Int,
        steeringDirectives: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n")
        sb.append("You are BlueOcean's Adversarial Project Auditor (Gauntlet Cycle $cycle of $maxCycles). ")
        sb.append("Rigorously audit the work below against the user's objective for bugs, missing requirements, edge cases, incomplete code, or repetition. ")
        sb.append("If the work is genuinely complete, accurate, and satisfies all user steering updates, start your response with the exact word VERIFIED followed by a 1-sentence summary. ")
        sb.append("Otherwise, start with DEFECTS_FOUND and list the exact numbered flaws to fix.<|im_end|>\n")
        sb.append("<|im_start|>user\n")
        sb.append("Objective:\n").append(objective.take(900)).append("\n\n")
        if (steeringDirectives.isNotEmpty()) {
            sb.append("Live User Steering Updates (MUST be satisfied):\n")
            steeringDirectives.forEach { sb.append("- ").append(it).append("\n") }
            sb.append("\n")
        }
        sb.append("Current Work to Audit:\n").append(currentWork.take(3200))
        sb.append("<|im_end|>\n<|im_start|>assistant\n<think>\n</think>\n")
        return sb.toString()
    }

    fun buildGauntletFixPrompt(
        objective: String,
        previousWork: String,
        auditFeedback: String,
        cycle: Int,
        steeringDirectives: List<String> = emptyList()
    ): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n")
        sb.append(STATIC_SYSTEM_PREFIX)
        sb.append(TASK_MODE_DIRECTIVE)
        sb.append("\n\nYou are executing Gauntlet Remediation Cycle $cycle. Fix EVERY defect identified by the auditor and apply all live user steering updates. Output the complete, upgraded solution (including full updated <blueocean_file name=\"...\"> files if applicable).<|im_end|>\n")
        sb.append("<|im_start|>user\n")
        sb.append("Objective:\n").append(objective.take(800)).append("\n\n")
        if (steeringDirectives.isNotEmpty()) {
            sb.append("Live User Steering Updates to Apply:\n")
            steeringDirectives.forEach { sb.append("- ").append(it).append("\n") }
            sb.append("\n")
        }
        sb.append("Previous Draft:\n").append(previousWork.take(2200)).append("\n\n")
        sb.append("Auditor Defects to Fix:\n").append(auditFeedback.take(1100))
        sb.append("<|im_end|>\n<|im_start|>assistant\n<think>\n")
        return sb.toString()
    }
}
