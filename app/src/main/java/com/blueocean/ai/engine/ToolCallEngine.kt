package com.blueocean.ai.engine

import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.assistant.ScreenAction
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ParsedToolCall(
    val name: String,
    val arguments: Map<String, String>,
    val rawBlock: String
)

data class ToolExecutionResult(
    val toolName: String,
    val resultSummary: String,
    val sources: List<WebSource> = emptyList(),
    val photos: List<WebPhoto> = emptyList(),
    val createdFile: ParsedFileSpec? = null,
    val proposedScreenAction: ScreenAction? = null
)

/**
 * Premier model-native Tool Calling Engine compatible with Liquid LFM3-1.7B, Qwen3.5, and Llama-3.2.
 *
 * Supports parsing BOTH frontier open-weight tool-call formats:
 * 1) Hermes JSON: `<tool_call>{"name": "web_search", "arguments": {"query": "..."}}</tool_call>`
 * 2) LFM3 / Qwen3.5 XML: `<tool_call><function=web_search><parameter=query>...</parameter></function></tool_call>`
 *    (plus `<|tool_call_start|>...<|tool_call_end|>` wrappers)
 */
object ToolCallEngine {

    private val toolCallBlockRegex = Regex(
        "(?:<tool_call>([\\s\\S]*?)</tool_call>|<\\|tool_call_start\\|>([\\s\\S]*?)<\\|tool_call_end\\|>)",
        RegexOption.IGNORE_CASE
    )

    private val xmlFunctionRegex = Regex(
        "<function=([a-zA-Z0-9_.-]+)>([\\s\\S]*?)(?:</function>|$)",
        RegexOption.IGNORE_CASE
    )

    private val xmlParamRegex = Regex(
        "<parameter=([a-zA-Z0-9_.-]+)>([\\s\\S]*?)(?:</parameter>|(?=<parameter=)|(?=</function>)|$)",
        RegexOption.IGNORE_CASE
    )

    fun buildToolsPromptBlock(
        includeScreenTools: Boolean = false,
        isVoiceCall: Boolean = false
    ): String = buildString {
        append("# Tools\n")
        append("Think and answer from your own knowledge by default. ONLY call a tool when you genuinely need external live facts, exact math, URL reading, or file/code verification.\n")
        append("NEVER call `web_search` for greetings, small talk (\"what's up\", \"how are you\"), opinions, general advice, coding, math, or timeless knowledge.\n")
        append("To call a tool, emit `<tool_call>{\"name\": \"...\", \"arguments\": {...}}</tool_call>` (or `<tool_call><function=NAME><parameter=KEY>VALUE</parameter></function></tool_call>`) and stop.\n")
        append("Available tools:\n")
        append("- `web_search(query, type)`: Search live web (`type`: `web`, `news`, or `images`). Use ONLY for current events, breaking news, live prices/weather, or photos.\n")
        append("- `fetch_url(url)`: Fetch and read clean text from an https:// URL.\n")
        append("- `calculate(expression)`: Evaluate exact math expressions (e.g. `(19.5 * 42) / 3.14`).\n")
        if (!isVoiceCall) {
            append("- `create_file(filename, content)`: Create a downloadable code, HTML, JSON, CSV, Python, or document file (only when a downloadable file is requested).\n")
            append("- `validate_code(language, code)`: Check HTML/JS/CSS/JSON/Python/Kotlin syntax and runtime defects before finalizing.\n")
        }
        if (includeScreenTools) {
            append("- `screen_action(action, target, text)`: Interact with the user's phone screen (`action`: `tap`, `long_press`, `type`, `scroll_down`, `scroll_up`, `swipe_left`, `swipe_right`, `back`, `home`, `open_app`, `copy`).\n")
        }
        append("Wait for `<tool_response>` before answering.")
    }

    fun parseToolCalls(rawModelOutput: String, maxCalls: Int = 3): List<ParsedToolCall> {
        if (rawModelOutput.isBlank()) return emptyList()
        // Strip <think>...</think> so we only execute tool calls the model actually emitted as actions
        val withoutClosedThink = rawModelOutput.replace(
            Regex("<(?:think|thought|reasoning)>[\\s\\S]*?</(?:think|thought|reasoning)>", RegexOption.IGNORE_CASE),
            ""
        )
        val out = mutableListOf<ParsedToolCall>()
        for (match in toolCallBlockRegex.findAll(withoutClosedThink)) {
            if (out.size >= maxCalls) break
            val inner = (match.groupValues[1].ifBlank { match.groupValues[2] }).trim()
            if (inner.isBlank()) continue
            val parsed = parseSingleToolBody(inner, match.value)
            if (parsed != null) out += parsed
        }
        return out
    }

    private fun parseSingleToolBody(body: String, rawBlock: String): ParsedToolCall? {
        // 1. Try XML <function=name><parameter=key>val</parameter></function>
        val fnMatch = xmlFunctionRegex.find(body)
        if (fnMatch != null) {
            val name = fnMatch.groupValues[1].trim()
            val paramsBody = fnMatch.groupValues[2]
            val args = linkedMapOf<String, String>()
            for (pm in xmlParamRegex.findAll(paramsBody)) {
                val key = pm.groupValues[1].trim()
                val value = pm.groupValues[2].trim()
                if (key.isNotEmpty()) args[key] = value
            }
            if (name.isNotEmpty()) return ParsedToolCall(name, args, rawBlock)
        }

        // 2. Try Hermes JSON {"name": "...", "arguments": {...}}
        val jsonStart = body.indexOf('{')
        val jsonEnd = body.lastIndexOf('}')
        if (jsonStart >= 0 && jsonEnd > jsonStart) {
            val jsonCandidate = body.substring(jsonStart, jsonEnd + 1)
            val obj = runCatching { JSONObject(jsonCandidate) }.getOrNull()
            if (obj != null) {
                val name = obj.optString("name").trim()
                if (name.isNotEmpty()) {
                    val args = linkedMapOf<String, String>()
                    val rawArgs = obj.opt("arguments") ?: obj.opt("parameters")
                    when (rawArgs) {
                        is JSONObject -> {
                            val keys = rawArgs.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                args[k] = rawArgs.opt(k)?.toString().orEmpty()
                            }
                        }
                        is String -> {
                            val nested = runCatching { JSONObject(rawArgs) }.getOrNull()
                            if (nested != null) {
                                val keys = nested.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    args[k] = nested.opt(k)?.toString().orEmpty()
                                }
                            }
                        }
                    }
                    return ParsedToolCall(name, args, rawBlock)
                }
            }
        }
        return null
    }

    fun formatToolResponsesTurn(results: List<ToolExecutionResult>, template: ChatTemplate): String {
        val sb = StringBuilder()
        val body = results.joinToString("\n") { res ->
            val payload = JSONObject().apply {
                put("name", res.toolName)
                put("result", res.resultSummary.take(2600))
            }
            "<tool_response>\n$payload\n</tool_response>"
        }
        if (template == ChatTemplate.LLAMA3) {
            sb.append("<|start_header_id|>ipython<|end_header_id|>\n\n")
            sb.append(body)
            sb.append("<|eot_id|>")
        } else {
            sb.append("<|im_start|>user\n")
            sb.append(body)
            sb.append("<|im_end|>\n")
        }
        return sb.toString()
    }

    suspend fun executeToolCall(
        call: ParsedToolCall,
        searchEngine: WebSearchEngine,
        searchConfig: SearchConfig
    ): ToolExecutionResult {
        val normalizedName = call.name.lowercase(Locale.US).trim()
        return when (normalizedName) {
            "web_search", "search_web", "search" -> {
                val q = call.arguments["query"].orEmpty().ifBlank { call.arguments["q"].orEmpty() }.trim()
                val type = call.arguments["type"].orEmpty().lowercase(Locale.US)
                if (q.isBlank()) {
                    ToolExecutionResult(call.name, "Error: query parameter is required.")
                } else {
                    val outcome = searchEngine.searchAndFetch(
                        query = q,
                        config = searchConfig,
                        prePlanned = true,
                        isTimeSensitiveOverride = type == "news" || WebSearchEngine.isTimeSensitiveQuery(q),
                        isPhotoOverride = type == "images" || type == "image" || WebSearchEngine.isPhotoQuery(q)
                    )
                    val summary = if (outcome.sources.isEmpty() && outcome.photos.isEmpty()) {
                        "No live web results found for \"$q\" (${outcome.failureReason ?: "offline or blocked"})."
                    } else {
                        buildString {
                            if (outcome.sources.isNotEmpty()) {
                                outcome.sources.take(5).forEach { s ->
                                    append("[${s.index}] ${s.title} (${s.domain})\n")
                                    append(s.fullText.ifBlank { s.snippet }.take(420)).append("\n\n")
                                }
                            }
                            if (outcome.photos.isNotEmpty()) {
                                append("Photos found: ${outcome.photos.size} (${outcome.photos.joinToString("; ") { it.caption.take(40) }})")
                            }
                        }.trim()
                    }
                    ToolExecutionResult(
                        toolName = call.name,
                        resultSummary = summary,
                        sources = outcome.sources,
                        photos = outcome.photos
                    )
                }
            }

            "fetch_url", "open_url", "read_url" -> {
                val url = call.arguments["url"].orEmpty().trim()
                if (!url.startsWith("https://", ignoreCase = true)) {
                    ToolExecutionResult(call.name, "Error: only https:// URLs are supported.")
                } else {
                    val page = searchEngine.fetchReadableUrl(url)
                    if (page == null) {
                        ToolExecutionResult(call.name, "Failed to fetch or extract readable text from $url.")
                    } else {
                        val src = WebSource(
                            index = 1,
                            title = page.first,
                            url = url,
                            domain = url.substringAfter("://").substringBefore("/").lowercase(Locale.US),
                            snippet = page.second.take(260),
                            fullText = page.second,
                            provider = "Direct Fetch"
                        )
                        ToolExecutionResult(
                            toolName = call.name,
                            resultSummary = "Title: ${page.first}\n\n${page.second.take(2200)}",
                            sources = listOf(src)
                        )
                    }
                }
            }

            "calculate", "calc", "math" -> {
                val expr = call.arguments["expression"].orEmpty()
                    .ifBlank { call.arguments["expr"].orEmpty() }
                    .trim()
                val res = NeonAgentOrchestrator.evaluateSafeMath(expr)
                val msg = res.fold(
                    onSuccess = { "$expr = $it" },
                    onFailure = { "Calculation error: ${it.message}" }
                )
                ToolExecutionResult(call.name, msg)
            }

            "create_file", "write_file" -> {
                val rawName = call.arguments["filename"].orEmpty()
                    .ifBlank { call.arguments["name"].orEmpty() }
                    .ifBlank { call.arguments["path"].orEmpty() }
                val content = call.arguments["content"].orEmpty()
                if (rawName.isBlank() || content.isBlank()) {
                    ToolExecutionResult(call.name, "Error: both filename and content are required.")
                } else {
                    val safe = FileArtifactEngine.sanitizeFileName(rawName)
                    ToolExecutionResult(
                        toolName = call.name,
                        resultSummary = "Prepared file `$safe` (${content.length} chars).",
                        createdFile = ParsedFileSpec(safe, content)
                    )
                }
            }

            "validate_code", "lint_code", "check_code" -> {
                val lang = call.arguments["language"].orEmpty().lowercase(Locale.US).trim()
                val code = call.arguments["code"].orEmpty()
                val report = validateCodeSnippet(lang, code)
                ToolExecutionResult(call.name, report)
            }

            "screen_action", "phone_action" -> {
                val actionName = call.arguments["action"].orEmpty().lowercase(Locale.US).trim()
                val target = call.arguments["target"].orEmpty().trim()
                val text = call.arguments["text"].orEmpty().trim()
                val mapped: ScreenAction? = when (actionName) {
                    "tap", "click", "press" -> target.ifBlank { text }.takeIf { it.isNotBlank() }?.let { ScreenAction.ClickText(it) }
                    "long_press", "long_click" -> target.ifBlank { text }.takeIf { it.isNotBlank() }?.let { ScreenAction.LongClickText(it) }
                    "type", "enter", "input" -> text.ifBlank { target }.takeIf { it.isNotBlank() }?.let {
                        ScreenAction.TypeText(it, targetHint = target.takeIf { h -> h.isNotBlank() && h != it })
                    }
                    "scroll_down", "swipe_down" -> ScreenAction.ScrollDown
                    "scroll_up", "swipe_up" -> ScreenAction.ScrollUp
                    "swipe_left" -> ScreenAction.SwipeLeft
                    "swipe_right" -> ScreenAction.SwipeRight
                    "back", "go_back" -> ScreenAction.GoBack
                    "home", "go_home" -> ScreenAction.GoHome
                    "open_app", "launch_app" -> target.ifBlank { text }.takeIf { it.isNotBlank() }?.let { ScreenAction.OpenApp(it) }
                    "copy" -> text.ifBlank { target }.takeIf { it.isNotBlank() }?.let { ScreenAction.CopyText(it) }
                    else -> null
                }
                if (mapped == null) {
                    ToolExecutionResult(call.name, "Unknown or incomplete screen_action '$actionName'.")
                } else {
                    ToolExecutionResult(
                        toolName = call.name,
                        resultSummary = "Screen action queued for user confirmation: $actionName ${target.ifBlank { text }}".trim(),
                        proposedScreenAction = mapped
                    )
                }
            }

            else -> ToolExecutionResult(call.name, "Unknown tool '${call.name}'.")
        }
    }

    fun validateCodeSnippet(language: String, code: String): String {
        if (code.isBlank()) return "Error: code is empty."
        val lang = language.lowercase(Locale.US)
        if (lang in setOf("html", "htm", "canvas", "svg")) {
            val defect = CanvasPreviewEngine.detectCodeDefects(code)
            return if (defect == null) "VALID: HTML/JS/CSS passed syntax and visual checks."
            else "DEFECT_FOUND: $defect"
        }
        if (lang == "json") {
            val trimmed = code.trim()
            return runCatching {
                if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
                "VALID: JSON parsed cleanly."
            }.getOrElse { "DEFECT_FOUND: Invalid JSON (${it.message})" }
        }
        val balanceDefect = checkBalancedDelimiters(code)
        return if (balanceDefect == null) {
            "VALID: ${lang.ifBlank { "Code" }} delimiter & string-literal check passed (${code.lines().size} lines)."
        } else {
            "DEFECT_FOUND: $balanceDefect"
        }
    }

    private fun checkBalancedDelimiters(code: String): String? {
        var parens = 0
        var braces = 0
        var brackets = 0
        var inSingle = false
        var inDouble = false
        var escaped = false
        for (ch in code) {
            if (escaped) {
                escaped = false
                continue
            }
            if ((inSingle || inDouble) && ch == '\\') {
                escaped = true
                continue
            }
            if (!inDouble && ch == '\'') {
                inSingle = !inSingle
                continue
            }
            if (!inSingle && ch == '"') {
                inDouble = !inDouble
                continue
            }
            if (inSingle || inDouble) continue
            when (ch) {
                '(' -> parens++
                ')' -> parens--
                '{' -> braces++
                '}' -> braces--
                '[' -> brackets++
                ']' -> brackets--
            }
            if (parens < 0 || braces < 0 || brackets < 0) return "Unexpected closing delimiter '$ch'."
        }
        return when {
            inSingle || inDouble -> "Unclosed string literal."
            parens != 0 -> "Unbalanced parentheses (delta=$parens)."
            braces != 0 -> "Unbalanced curly braces (delta=$braces)."
            brackets != 0 -> "Unbalanced square brackets (delta=$brackets)."
            else -> null
        }
    }
}
