package com.blueocean.ai.engine

import android.content.Context
import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.assistant.DeviceToolsEngine
import com.blueocean.ai.assistant.ScreenAction
import com.blueocean.ai.assistant.ScreenInteractionBridge
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.MemorySaveOutcome
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.search.WebSearchEngine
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
    val proposedScreenAction: ScreenAction? = null,
    val missingPermission: String? = null,
    val memoryEvents: List<String> = emptyList()
)

/**
 * Model-native Tool Calling Engine for Gemma-4-E2B Uncensored with lazy on-demand get_tools discovery.
 *
 * Supports parsing BOTH frontier open-weight tool-call formats:
 * 1) Hermes JSON: `<tool_call>{"name": "web_search", "arguments": {"query": "..."}}</tool_call>`
 * 2) LFM3 / Qwen3.5 XML: `<tool_call><function=web_search><parameter=query>...</parameter></function></tool_call>`
 *    (plus `<|tool_call_start|>...<|tool_call_end|>` wrappers)
 */
object ToolCallEngine {

    private val NON_ALNUM_SPLIT_REGEX = Regex("[^a-z0-9]+")
    private val THOUGHT_PRE_STRIP_REGEX = Regex(
        "(?:<(?:think|thought|reasoning)>[\\s\\S]*?</(?:think|thought|reasoning)>|<\\|?channel\\|?>\\s*(?:thought|thinking|reasoning|analysis)\\b[\\s\\S]*?<\\|?\\s*channel\\s*\\|?>)",
        RegexOption.IGNORE_CASE
    )
    private val TRAILING_XML_TOOL_RESP_REGEX = Regex("<tool_response>[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val TRAILING_GEMMA_TOOL_RESP_REGEX = Regex("<\\|tool_response>[\\s\\S]*$", RegexOption.IGNORE_CASE)
    private val GEMMA_HEADER_CALL_REGEX = Regex("call:[a-zA-Z0-9_.-]+\\s*\\{")
    private val CLAIM_USER_ASKED_REGEX = Regex(
        "\\b(photo|photos|gallery|picture|pictures|flashlight|torch|timer|alarm|volume|mute|open|launch|call|text|sms|email|navigate|directions|calendar|reminder|notification|notifications|contact|contacts|tap|click|scroll|screen|settings|remember|forget|memory)\\b"
    )
    private val CLAIM_ASSISTANT_ACTION_REGEX = Regex(
        "\\b(i(?:'ve| have)?\\s+(?:turned|set|opened|launched|searched|checked|found|saved|deleted|updated|sent|drafted|started|toggled|adjusted|scrolled|tapped|clicked|navigated)|done[!. ]|flashlight is now|timer (?:is )?set|alarm (?:is )?set|searching your photos|checking your calendar)\\b"
    )
    private val WAKE_PREFIX_REGEX = Regex("""^(?:hey\s+)?(?:blueocean|blue\s+ocean)[,\s]+""", RegexOption.IGNORE_CASE)
    private val FLASH_TOGGLE_REGEX = Regex("""^(?:please\s+)?(?:turn|switch)\s+(on|off)\s+(?:the\s+|my\s+)?(?:flashlight|torch)$""")
    private val FLASH_SHORT_REGEX = Regex("""^(?:flashlight|torch)\s+(on|off)$""")
    private val VOLUME_SET_REGEX = Regex("""^(?:please\s+)?(?:set|turn)\s+(?:the\s+|my\s+)?(?:(media|ring|ringer|alarm|call)\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*%?$""")
    private val VOLUME_STEP_REGEX = Regex("""^(?:please\s+)?turn\s+(?:the\s+|my\s+)?(?:(media|ring|ringer|alarm|call)\s+)?volume\s+(up|down)$""")
    private val TIMER_BEFORE_REGEX = Regex("""^(?:please\s+)?(?:set|start)\s+(?:a\s+)?(\d{1,3})\s*(second|seconds|sec|secs|minute|minutes|min|mins|hour|hours|hr|hrs)\s+timer(?:\s+(?:for|called|named)\s+(.+))?$""")
    private val TIMER_FOR_REGEX = Regex("""^(?:please\s+)?(?:set|start)\s+(?:a\s+)?timer\s+for\s+(\d{1,3})\s*(second|seconds|sec|secs|minute|minutes|min|mins|hour|hours|hr|hrs)(?:\s+(?:for|called|named)\s+(.+))?$""")
    private val ALARM_SET_REGEX = Regex("""^(?:please\s+)?set\s+(?:an?\s+)?alarm\s+(?:for|at)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?(?:\s+(?:called|named|for)\s+(.+))?$""")
    private val CALL_PHONE_REGEX = Regex("""^(?:please\s+)?(?:call|dial|phone)\s+([a-zA-Z0-9 .,'+\-()]{2,40})$""", RegexOption.IGNORE_CASE)
    private val SMS_SEND_REGEX = Regex("""^(?:please\s+)?(?:text|sms|message)\s+([a-zA-Z0-9+\-]{2,24})\s+(?:saying\s+|that\s+)?(.{1,200})$""", RegexOption.IGNORE_CASE)
    private val NAVIGATE_REGEX = Regex("""^(?:please\s+)?(?:navigate\s+to|give\s+me\s+directions\s+to|directions\s+to|take\s+me\s+to)\s+(.{2,80})$""", RegexOption.IGNORE_CASE)
    private val SETTINGS_OPEN_REGEX = Regex("""^(?:please\s+)?open\s+(wifi|wi-fi|bluetooth|display|sound|battery|notifications|location|airplane|apps)\s+settings$""")
    private val APP_OPEN_REGEX = Regex("""^(?:please\s+)?(?:open|launch)\s+([a-zA-Z0-9 ._+\-]{2,32})$""", RegexOption.IGNORE_CASE)
    private val FLEX_TIME_REGEX = Regex("""(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""", RegexOption.IGNORE_CASE)
    private val FLEX_DURATION_UNIT_REGEX = Regex("""(\d+(?:\.\d+)?)\s*([a-z]*)""")

    private val toolCallBlockRegex = Regex(
        "(?:<tool_call>([\\s\\S]*?)</tool_call>|<\\|tool_call_start\\|>([\\s\\S]*?)<\\|tool_call_end\\|>|<\\|tool_call>([\\s\\S]*?)<tool_call\\|>)",
        RegexOption.IGNORE_CASE
    )

    private val gemmaNativeCallRegex = Regex(
        "^\\s*call:([a-zA-Z0-9_.-]+)\\s*\\{([\\s\\S]*)\\}\\s*$",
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

    private data class ToolParamDef(
        val name: String,
        val type: String,
        val description: String,
        val required: Boolean = false,
        val enumValues: List<String> = emptyList()
    )

    private data class ToolDef(
        val name: String,
        val description: String,
        val params: List<ToolParamDef> = emptyList()
    )

    private fun buildActiveToolDefs(
        includeScreenTools: Boolean,
        isVoiceCall: Boolean,
        enableMemoryTools: Boolean,
        enableDeviceTools: Boolean
    ): List<ToolDef> = buildList {
        add(
            ToolDef(
                name = "web_search",
                description = "Live internet search for current events, news, weather, prices, scores, or images.",
                params = listOf(
                    ToolParamDef("query", "STRING", "Concise search keywords", required = true),
                    ToolParamDef("type", "STRING", "Search mode", enumValues = listOf("web", "news", "images", "deep"))
                )
            )
        )
        add(
            ToolDef(
                name = "fetch_url",
                description = "Fetch readable text from an https:// URL.",
                params = listOf(ToolParamDef("url", "STRING", "Full https:// URL", required = true))
            )
        )
        add(
            ToolDef(
                name = "calculate",
                description = "Evaluate an exact math expression.",
                params = listOf(ToolParamDef("expression", "STRING", "Math expression e.g. (24*7)/3", required = true))
            )
        )
        if (enableDeviceTools) {
            add(ToolDef("device_info", "Get phone local time, date, timezone, battery level, RAM, and network status."))
            add(
                ToolDef(
                    name = "toggle_flashlight",
                    description = "Turn the phone rear camera flashlight/torch on or off.",
                    params = listOf(ToolParamDef("enabled", "BOOLEAN", "true to turn on, false to turn off", required = true))
                )
            )
            add(
                ToolDef(
                    name = "set_timer",
                    description = "Start a countdown timer on the phone clock.",
                    params = listOf(
                        ToolParamDef("seconds", "INTEGER", "Duration in seconds", required = true),
                        ToolParamDef("label", "STRING", "Optional timer label")
                    )
                )
            )
            add(
                ToolDef(
                    name = "set_alarm",
                    description = "Set a phone alarm for a 24-hour time.",
                    params = listOf(
                        ToolParamDef("hour", "INTEGER", "Hour 0-23", required = true),
                        ToolParamDef("minute", "INTEGER", "Minute 0-59", required = true),
                        ToolParamDef("label", "STRING", "Optional alarm label")
                    )
                )
            )
            add(
                ToolDef(
                    name = "make_phone_call",
                    description = "Call a contact by name or dial a phone number.",
                    params = listOf(ToolParamDef("target", "STRING", "Contact name (e.g. Mom) or phone number", required = true))
                )
            )
            add(
                ToolDef(
                    name = "draft_sms",
                    description = "Open a pre-filled text message (SMS) to a contact name or number.",
                    params = listOf(
                        ToolParamDef("to", "STRING", "Contact name or phone number", required = true),
                        ToolParamDef("body", "STRING", "Message text", required = true)
                    )
                )
            )
            add(
                ToolDef(
                    name = "draft_email",
                    description = "Open a pre-filled email draft to a contact or email address.",
                    params = listOf(
                        ToolParamDef("to", "STRING", "Contact name or email address", required = true),
                        ToolParamDef("subject", "STRING", "Email subject"),
                        ToolParamDef("body", "STRING", "Email body", required = true)
                    )
                )
            )
            add(
                ToolDef(
                    name = "navigate_to",
                    description = "Start turn-by-turn Maps navigation to a place or address.",
                    params = listOf(
                        ToolParamDef("destination", "STRING", "Address or place name", required = true),
                        ToolParamDef("mode", "STRING", "Travel mode", enumValues = listOf("driving", "walking", "bicycling", "transit"))
                    )
                )
            )
            add(
                ToolDef(
                    name = "open_app",
                    description = "Open an installed app by name (e.g. Spotify, YouTube, Maps, Settings).",
                    params = listOf(ToolParamDef("app_name", "STRING", "App name", required = true))
                )
            )
            add(
                ToolDef(
                    name = "control_media",
                    description = "Control active media/music playback.",
                    params = listOf(
                        ToolParamDef("command", "STRING", "Playback action", required = true, enumValues = listOf("play_pause", "play", "pause", "next", "previous", "stop"))
                    )
                )
            )
            add(
                ToolDef(
                    name = "set_volume",
                    description = "Change phone volume by percent (0-100) or direction (up, down, mute, unmute).",
                    params = listOf(
                        ToolParamDef("stream", "STRING", "Audio stream", enumValues = listOf("media", "ring", "alarm", "call")),
                        ToolParamDef("percent", "INTEGER", "Target percentage 0-100"),
                        ToolParamDef("direction", "STRING", "Relative change", enumValues = listOf("up", "down", "mute", "unmute"))
                    )
                )
            )
            add(
                ToolDef(
                    name = "open_system_settings",
                    description = "Open an Android Settings screen.",
                    params = listOf(
                        ToolParamDef("section", "STRING", "Settings panel", required = true, enumValues = listOf("wifi", "bluetooth", "display", "sound", "battery", "notifications", "location", "airplane", "apps", "main"))
                    )
                )
            )
            add(
                ToolDef(
                    name = "calendar_events",
                    description = "Read upcoming events from the user's phone calendar.",
                    params = listOf(
                        ToolParamDef("days", "INTEGER", "Days ahead to read (default 7)"),
                        ToolParamDef("query", "STRING", "Optional keyword filter")
                    )
                )
            )
            add(
                ToolDef(
                    name = "create_calendar_event",
                    description = "Add an event to the user's calendar.",
                    params = listOf(
                        ToolParamDef("title", "STRING", "Event title", required = true),
                        ToolParamDef("start_time", "STRING", "ISO datetime (YYYY-MM-DDTHH:MM), HH:MM, or relative (e.g. tomorrow 15:00)"),
                        ToolParamDef("location", "STRING", "Optional location"),
                        ToolParamDef("description", "STRING", "Optional notes")
                    )
                )
            )
            add(
                ToolDef(
                    name = "create_reminder",
                    description = "Schedule an on-device reminder notification in N minutes.",
                    params = listOf(
                        ToolParamDef("title", "STRING", "Reminder text", required = true),
                        ToolParamDef("minutes", "INTEGER", "Minutes from now", required = true)
                    )
                )
            )
            add(
                ToolDef(
                    name = "read_notifications",
                    description = "Read recent on-device notifications.",
                    params = listOf(ToolParamDef("query", "STRING", "Optional app or keyword filter"))
                )
            )
            add(
                ToolDef(
                    name = "contacts_lookup",
                    description = "Look up a contact's phone number or email on the phone.",
                    params = listOf(ToolParamDef("query", "STRING", "Contact name", required = true))
                )
            )
            add(
                ToolDef(
                    name = "search_photos",
                    description = "Search photos in the user's phone gallery.",
                    params = listOf(ToolParamDef("query", "STRING", "Album, filename, or date keyword"))
                )
            )
            add(
                ToolDef(
                    name = "inspect_photo",
                    description = "Inspect a phone photo on-device using EXIF, OCR text, and object recognition.",
                    params = listOf(
                        ToolParamDef("uri", "STRING", "content:// URI from search_photos"),
                        ToolParamDef("query", "STRING", "Fallback search hint if uri omitted")
                    )
                )
            )
        }
        if (enableMemoryTools) {
            add(
                ToolDef(
                    name = "save_memory",
                    description = "Save a durable user fact or preference.",
                    params = listOf(
                        ToolParamDef("content", "STRING", "Fact to remember", required = true),
                        ToolParamDef("category", "STRING", "Memory category", enumValues = listOf("profile", "preferences", "instructions", "projects", "people", "facts"))
                    )
                )
            )
            add(
                ToolDef(
                    name = "list_memories",
                    description = "Search or list saved user memories.",
                    params = listOf(ToolParamDef("query", "STRING", "Optional keyword"))
                )
            )
            add(
                ToolDef(
                    name = "update_memory",
                    description = "Update an existing saved memory by its numeric id.",
                    params = listOf(
                        ToolParamDef("id", "INTEGER", "Memory ID", required = true),
                        ToolParamDef("fact", "STRING", "Updated fact text", required = true),
                        ToolParamDef("category", "STRING", "Optional updated category")
                    )
                )
            )
            add(
                ToolDef(
                    name = "delete_memory",
                    description = "Forget a saved memory by its numeric id.",
                    params = listOf(ToolParamDef("id", "INTEGER", "Memory ID", required = true))
                )
            )
        }
        if (!isVoiceCall) {
            add(
                ToolDef(
                    name = "create_file",
                    description = "Create a downloadable code, HTML, JSON, CSV, or text file when requested.",
                    params = listOf(
                        ToolParamDef("filename", "STRING", "Filename with extension", required = true),
                        ToolParamDef("content", "STRING", "Full file contents", required = true)
                    )
                )
            )
            add(
                ToolDef(
                    name = "validate_code",
                    description = "Validate syntax/delimiters of generated code before finalizing.",
                    params = listOf(
                        ToolParamDef("language", "STRING", "Language e.g. html, python, json, kotlin", required = true),
                        ToolParamDef("code", "STRING", "Code snippet", required = true)
                    )
                )
            )
        }
        if (includeScreenTools) {
            add(
                ToolDef(
                    name = "screen_action",
                    description = "Autonomously read and interact with any open app on the phone screen (scroll feeds, open posts/comments, tap elements by node_id or label, or describe on-screen images).",
                    params = listOf(
                        ToolParamDef("action", "STRING", "UI action", required = true, enumValues = listOf("read_screen", "tap", "long_press", "type", "scroll_down", "scroll_up", "swipe_left", "swipe_right", "back", "home", "open_app", "describe_image", "copy")),
                        ToolParamDef("node_id", "INTEGER", "Numeric element [id] from read_screen to tap or inspect"),
                        ToolParamDef("target", "STRING", "Visible button/label or app name"),
                        ToolParamDef("text", "STRING", "Text to type or copy")
                    )
                )
            )
        }
    }

    private fun formatGemma4Declaration(tool: ToolDef): String = buildString {
        append("<|tool>declaration:").append(tool.name).append("{description:<|\"|>").append(tool.description).append("<|\"|>")
        if (tool.params.isNotEmpty()) {
            append(",parameters:{properties:{")
            val sorted = tool.params.sortedBy { it.name }
            sorted.forEachIndexed { idx, p ->
                if (idx > 0) append(',')
                append(p.name).append(":{description:<|\"|>").append(p.description).append("<|\"|>")
                if (p.enumValues.isNotEmpty()) {
                    append(",enum:[")
                    p.enumValues.forEachIndexed { ei, ev ->
                        if (ei > 0) append(',')
                        append("<|\"|>").append(ev).append("<|\"|>")
                    }
                    append(']')
                }
                append(",type:<|\"|>").append(p.type.uppercase(Locale.US)).append("<|\"|>}")
            }
            append('}')
            val req = sorted.filter { it.required }
            if (req.isNotEmpty()) {
                append(",required:[")
                req.forEachIndexed { ri, p ->
                    if (ri > 0) append(',')
                    append("<|\"|>").append(p.name).append("<|\"|>")
                }
                append(']')
            }
            append(",type:<|\"|>OBJECT<|\"|>}")
        }
        append("}<tool|>")
    }

    private fun formatChatMlToolJson(tool: ToolDef): String {
        val props = JSONObject()
        val req = JSONArray()
        for (p in tool.params) {
            val po = JSONObject()
            po.put("type", p.type.lowercase(Locale.US))
            po.put("description", p.description)
            if (p.enumValues.isNotEmpty()) {
                po.put("enum", JSONArray(p.enumValues))
            }
            props.put(p.name, po)
            if (p.required) req.put(p.name)
        }
        val params = JSONObject().apply {
            put("type", "object")
            put("properties", props)
            if (req.length() > 0) put("required", req)
        }
        val fn = JSONObject().apply {
            put("name", tool.name)
            put("description", tool.description)
            put("parameters", params)
        }
        return JSONObject().apply {
            put("type", "function")
            put("function", fn)
        }.toString()
    }

    /**
     * Ultra-compact (~45 tokens) lazy tool-discovery prompt block for Gemma-4 chat.
     * Instead of dumping all 28 tool schemas (~1,471 tokens) into every turn, exposes only `get_tools`
     * so normal chat stays fast and KV-cached; when a tool is needed, the model calls `get_tools`
     * and receives the matching category schemas in `<|tool_response>` on the next hop.
     */
    fun buildLazyToolsPromptBlock(
        includeScreenTools: Boolean = false,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        chatTemplate: ChatTemplate = ChatTemplate.GEMMA4
    ): String {
        val cats = buildList {
            if (enableDeviceTools) add("device")
            add("web")
            if (enableMemoryTools) add("memory")
            if (enableDeviceTools) add("photos")
            add("files")
            if (includeScreenTools) add("screen")
            add("all")
        }.joinToString("|")
        val metaTool = ToolDef(
            name = "get_tools",
            description = "Load available tool schemas on demand before calling a tool. Categories: $cats.",
            params = listOf(
                ToolParamDef("category", "string", "Category ($cats). Default: all.", required = false)
            )
        )
        return when (chatTemplate) {
            ChatTemplate.GEMMA4 -> buildString {
                append("Answer directly from your own knowledge by default. ")
                append("If you need a phone action, live web search, saved memory, photo lookup, file creation, or screen control, first call `<|tool_call>call:get_tools{category:<|\"|>" + "CATEGORY" + "<|\"|>}<tool_call|>` to load the exact tool schemas, then call the tool.\n")
                append(formatGemma4Declaration(metaTool))
            }
            else -> buildToolsPromptBlock(
                includeScreenTools = includeScreenTools,
                isVoiceCall = false,
                enableMemoryTools = enableMemoryTools,
                enableDeviceTools = enableDeviceTools,
                chatTemplate = chatTemplate,
                lazyDiscovery = false
            )
        }
    }

    fun formatToolsForCategory(
        category: String,
        includeScreenTools: Boolean = true,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        chatTemplate: ChatTemplate = ChatTemplate.GEMMA4
    ): String {
        val all = buildActiveToolDefs(includeScreenTools, isVoiceCall = false, enableMemoryTools = enableMemoryTools, enableDeviceTools = enableDeviceTools)
        val cat = category.lowercase(Locale.US).trim()
        val filtered = when (cat) {
            "web", "search" -> all.filter { it.name in setOf("web_search", "fetch_url", "calculate") }
            "memory", "memories" -> all.filter { it.name.contains("memory") || it.name.contains("memories") }
            "photos", "photo", "gallery" -> all.filter { it.name in setOf("search_photos", "inspect_photo") }
            "files", "file", "code" -> all.filter { it.name in setOf("create_file", "validate_code", "calculate") }
            "screen", "ui" -> all.filter { it.name == "screen_action" }
            "device", "phone" -> all.filter {
                it.name in setOf(
                    "device_info", "toggle_flashlight", "set_timer", "set_alarm", "make_phone_call", "draft_sms",
                    "draft_email", "navigate_to", "open_app", "control_media", "set_volume",
                    "open_system_settings", "calendar_events", "create_calendar_event",
                    "create_reminder", "read_notifications", "contacts_lookup"
                )
            }
            else -> all
        }.ifEmpty { all }
        return buildString {
            append("Available tools ($cat). Emit `<|tool_call>call:NAME{arg:<|\"|>value<|\"|>}<tool_call|>` now:\n")
            for (t in filtered) {
                if (chatTemplate == ChatTemplate.GEMMA4) {
                    append(formatGemma4Declaration(t)).append('\n')
                } else {
                    append(formatChatMlToolJson(t)).append('\n')
                }
            }
        }.trim()
    }

    fun buildToolsPromptBlock(
        includeScreenTools: Boolean = false,
        isVoiceCall: Boolean = false,
        enableMemoryTools: Boolean = true,
        enableDeviceTools: Boolean = true,
        chatTemplate: ChatTemplate = ChatTemplate.CHATML,
        lazyDiscovery: Boolean = false
    ): String {
        if (lazyDiscovery && chatTemplate == ChatTemplate.GEMMA4 && !isVoiceCall) {
            return buildLazyToolsPromptBlock(
                includeScreenTools = includeScreenTools,
                enableMemoryTools = enableMemoryTools,
                enableDeviceTools = enableDeviceTools,
                chatTemplate = chatTemplate
            )
        }
        val tools = buildActiveToolDefs(includeScreenTools, isVoiceCall, enableMemoryTools, enableDeviceTools)
        return when (chatTemplate) {
            ChatTemplate.GEMMA4 -> buildString {
                append("Answer directly from your own knowledge by default. ONLY call a tool when the user wants a phone action, personal phone data, live web search, saved memory, math, or a file. ")
                append("NEVER call `web_search` for greetings, small talk, phone controls, opinions, coding, math, or timeless facts. ")
                append("When calling any tool, emit `<|tool_call>call:NAME{arg:<|\"|>value<|\"|>}<tool_call|>` and stop to wait for the tool response.")
                for (t in tools) {
                    append(formatGemma4Declaration(t))
                }
            }
            ChatTemplate.CHATML -> buildString {
                append("# Tools\n\n")
                append("Answer directly from your own knowledge by default. ONLY call a function when the user wants a phone action, personal phone data, live web search, saved memory, math, or a file.\n")
                append("NEVER call `web_search` for greetings, small talk, phone controls, opinions, coding, math, or timeless facts.\n\n")
                append("You have access to the following functions:\n\n<tools>\n")
                for (t in tools) {
                    append(formatChatMlToolJson(t)).append('\n')
                }
                append("</tools>\n\n")
                append("If you choose to call a function ONLY reply in the following format with NO suffix:\n\n")
                append("<tool_call>\n<function=example_function_name>\n<parameter=example_parameter_1>\nvalue_1\n</parameter>\n</function>\n</tool_call>\n\n")
                append("Wait for `<tool_response>` before giving your final answer.")
            }
            ChatTemplate.LLAMA3 -> buildString {
                append("# Tools\n")
                append("Answer directly from your own knowledge by default. ONLY call a tool for phone actions, personal phone data, live web info, memories, or exact math.\n")
                append("Emit `<tool_call>{\"name\": \"...\", \"arguments\": {...}}</tool_call>` and stop.\n")
                for (t in tools) {
                    val sig = t.params.joinToString(", ") { it.name }
                    append("- `").append(t.name).append('(').append(sig).append(")`: ").append(t.description).append('\n')
                }
                append("Wait for `<tool_response>` before answering.")
            }
        }
    }

    fun parseToolCalls(rawModelOutput: String, maxCalls: Int = 3): List<ParsedToolCall> {
        if (rawModelOutput.isBlank()) return emptyList()
        val withoutClosedThink = rawModelOutput.replace(
            Regex("(?:<(?:think|thought|reasoning)>[\\s\\S]*?</(?:think|thought|reasoning)>|<\\|channel>thought\\b[\\s\\S]*?<channel\\|>)", RegexOption.IGNORE_CASE),
            ""
        )
        val out = mutableListOf<ParsedToolCall>()
        for (match in toolCallBlockRegex.findAll(withoutClosedThink)) {
            if (out.size >= maxCalls) break
            val inner = (match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }).trim()
            if (inner.isBlank()) continue
            val parsedList = parseMultiOrSingleToolBody(inner, match.value)
            for (p in parsedList) {
                if (out.size >= maxCalls) break
                out += p
            }
        }
        // Recover complete call inside an unclosed <tool_call> or <|tool_call> at EOF (common on maxTokens or <|tool_response> cutoff)
        if (out.isEmpty()) {
            if (withoutClosedThink.contains("<tool_call>", ignoreCase = true)) {
                val tail = withoutClosedThink.substringAfterLast("<tool_call>")
                    .replace(Regex("<tool_response>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
                    .trim()
                parseSingleToolBody(tail, "<tool_call>$tail")?.let { out += it }
            } else if (withoutClosedThink.contains("<|tool_call>", ignoreCase = true)) {
                val tail = withoutClosedThink.substringAfterLast("<|tool_call>")
                    .replace(Regex("<\\|tool_response>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
                    .trim()
                parseSingleToolBody(tail, "<|tool_call>$tail")?.let { out += it }
            } else {
                // Depth-aware bare Gemma 4 call recovery (handles nested braces & <|"|> strings)
                extractBalancedGemmaCalls(withoutClosedThink, maxCalls).forEach { candidate ->
                    if (out.size < maxCalls) {
                        parseSingleToolBody(candidate, candidate)?.let { out += it }
                    }
                }
            }
        }
        // Fallback: if Gemma 4 accidentally emitted a valid tool call inside <|channel>thought (or no visible answer exists outside think), recover it instead of silently dropping it
        val hasGemmaThoughtChannel = rawModelOutput.contains("<|channel>thought", ignoreCase = true)
        if (out.isEmpty() && rawModelOutput.length != withoutClosedThink.length && (hasGemmaThoughtChannel || withoutClosedThink.isBlank())) {
            for (match in toolCallBlockRegex.findAll(rawModelOutput)) {
                if (out.size >= maxCalls) break
                val inner = (match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }).trim()
                if (inner.isBlank()) continue
                for (p in parseMultiOrSingleToolBody(inner, match.value)) {
                    if (out.size >= maxCalls) break
                    out += p
                }
            }
            if (out.isEmpty()) {
                extractBalancedGemmaCalls(rawModelOutput, maxCalls).forEach { candidate ->
                    if (out.size < maxCalls) {
                        parseSingleToolBody(candidate, candidate)?.let { out += it }
                    }
                }
            }
        }
        return out
    }

    /** Depth-aware extractor for `call:tool_name{...}` handling nested `{}` and `<|"|>`/`"..."` strings. */
    private fun extractBalancedGemmaCalls(text: String, maxCalls: Int): List<String> {
        val results = mutableListOf<String>()
        val headerRegex = Regex("call:[a-zA-Z0-9_.-]+\\s*\\{")
        val gemmaQuote = "<|\"|>"
        var searchFrom = 0
        while (results.size < maxCalls && searchFrom < text.length) {
            val m = headerRegex.find(text, searchFrom) ?: break
            val openBrace = m.range.last
            var i = openBrace + 1
            var depth = 1
            var inGemmaStr = false
            var inAsciiQuote: Char? = null
            while (i < text.length && depth > 0) {
                if (inGemmaStr) {
                    if (text.startsWith(gemmaQuote, i)) {
                        inGemmaStr = false
                        i += gemmaQuote.length
                        continue
                    }
                    i++
                } else if (inAsciiQuote != null) {
                    if (text[i] == '\\' && i + 1 < text.length) {
                        i += 2
                        continue
                    }
                    if (text[i] == inAsciiQuote) inAsciiQuote = null
                    i++
                } else {
                    if (text.startsWith(gemmaQuote, i)) {
                        inGemmaStr = true
                        i += gemmaQuote.length
                        continue
                    }
                    when (text[i]) {
                        '"', '\'' -> inAsciiQuote = text[i]
                        '{' -> depth++
                        '}' -> depth--
                    }
                    i++
                }
            }
            if (depth == 0) {
                results += text.substring(m.range.first, i)
                searchFrom = i
            } else {
                searchFrom = openBrace + 1
            }
        }
        return results
    }

    /**
     * Detects when the model narrates having performed a phone/tool action ("I searched your photos",
     * "I turned on the flashlight", "I opened Settings") without actually emitting a tool call.
     */
    /**
     * Tier 2 Hybrid Top-K Tool Pruner (PewDiePie Ajax Router pattern, <5 ms on ARM CPU):
     * Ranks all active tools by weighted keyword/synonym overlap + nightly learned tool_skills
     * and returns the top-K tool names to focus Gemma 4 without invalidating the static KV prefix.
     */
    fun selectTopToolsForQuery(
        userQuery: String,
        includeScreenTools: Boolean,
        enableMemoryTools: Boolean,
        enableDeviceTools: Boolean,
        isVoiceCall: Boolean = false,
        learnedSkillTools: List<String> = emptyList(),
        maxTools: Int = 8
    ): List<String> {
        val active = buildActiveToolDefs(
            includeScreenTools = includeScreenTools,
            isVoiceCall = isVoiceCall,
            enableMemoryTools = enableMemoryTools,
            enableDeviceTools = enableDeviceTools
        )
        val q = userQuery.lowercase()
        val qTokens = q.split(NON_ALNUM_SPLIT_REGEX).filter { it.length >= 2 }.toSet()
        val synonyms = mapOf(
            "device_info" to setOf("battery", "storage", "ram", "memory", "wifi", "bluetooth", "time", "date", "phone", "status", "device", "system", "timezone"),
            "search_photos" to setOf("photo", "photos", "picture", "pictures", "gallery", "image", "images", "screenshot", "receipt", "camera"),
            "inspect_photo" to setOf("photo", "picture", "read", "ocr", "receipt", "screenshot", "image", "text"),
            "screen_action" to setOf("screen", "tap", "click", "scroll", "swipe", "type", "button", "app", "open", "back", "home"),
            "toggle_flashlight" to setOf("flashlight", "torch", "light", "flash"),
            "set_timer" to setOf("timer", "countdown", "minutes", "seconds"),
            "set_alarm" to setOf("alarm", "wake", "morning"),
            "make_phone_call" to setOf("call", "dial", "phone", "ring"),
            "draft_sms" to setOf("text", "sms", "message"),
            "draft_email" to setOf("email", "mail", "gmail"),
            "navigate_to" to setOf("navigate", "directions", "map", "maps", "route", "drive"),
            "open_app" to setOf("open", "launch", "start", "app"),
            "control_media" to setOf("play", "pause", "skip", "next", "previous", "music", "song", "spotify"),
            "set_volume" to setOf("volume", "louder", "quieter", "mute", "unmute", "sound"),
            "calendar_events" to setOf("calendar", "schedule", "agenda", "meeting", "meetings", "event", "events"),
            "create_calendar_event" to setOf("schedule", "calendar", "event", "meeting", "book"),
            "create_reminder" to setOf("remind", "reminder", "todo", "task"),
            "read_notifications" to setOf("notification", "notifications", "alerts", "missed"),
            "contacts_lookup" to setOf("contact", "contacts", "number", "email", "address"),
            "save_memory" to setOf("remember", "save", "note", "memory"),
            "list_memories" to setOf("remember", "memories", "know", "about"),
            "update_memory" to setOf("update", "change", "memory", "correct"),
            "delete_memory" to setOf("forget", "delete", "remove", "memory"),
            "web_search" to setOf("search", "look", "latest", "news", "price", "weather", "web", "online")
        )
        val skillBoost = learnedSkillTools.toSet()
        return active.map { def ->
            var score = 0
            val nameTokens = def.name.split("_").toSet()
            score += qTokens.intersect(nameTokens).size * 6
            val syn = synonyms[def.name].orEmpty()
            score += qTokens.intersect(syn).size * 8
            val descTokens = def.description.lowercase().split(NON_ALNUM_SPLIT_REGEX).filter { it.length >= 3 }.toSet()
            score += qTokens.intersect(descTokens).size * 2
            if (def.name in skillBoost) score += 12
            if (def.name == "screen_action" && includeScreenTools) score += 2
            score to def.name
        }
            .sortedByDescending { it.first }
            .filter { it.first > 0 }
            .take(maxTools)
            .map { it.second }
    }

    fun looksLikeUnfulfilledToolClaim(userQuery: String, assistantText: String): Boolean {
        val q = userQuery.lowercase()
        val a = assistantText.lowercase()
        if (a.isBlank()) return false
        if (!CLAIM_USER_ASKED_REGEX.containsMatchIn(q)) return false
        return CLAIM_ASSISTANT_ACTION_REGEX.containsMatchIn(a)
    }

    private fun parseMultiOrSingleToolBody(body: String, rawBlock: String): List<ParsedToolCall> {
        val fnMatches = xmlFunctionRegex.findAll(body).toList()
        if (fnMatches.size > 1) {
            return fnMatches.mapNotNull { fm ->
                val name = fm.groupValues[1].trim()
                val args = linkedMapOf<String, String>()
                for (pm in xmlParamRegex.findAll(fm.groupValues[2])) {
                    val k = pm.groupValues[1].trim()
                    val v = pm.groupValues[2].trim()
                    if (k.isNotEmpty()) args[k] = v
                }
                if (name.isNotEmpty()) ParsedToolCall(name, args, fm.value) else null
            }
        }
        return listOfNotNull(parseSingleToolBody(body, rawBlock))
    }

    private fun parseGemmaNativeArgs(body: String): Map<String, String> {
        val args = linkedMapOf<String, String>()
        val quoteToken = "<|\"|>"
        var i = 0
        val n = body.length
        while (i < n) {
            while (i < n && (body[i].isWhitespace() || body[i] == ',')) i++
            if (i >= n) break
            val colon = body.indexOf(':', i)
            if (colon <= i) break
            val key = body.substring(i, colon).trim().trim('"', '\'')
            i = colon + 1
            while (i < n && body[i].isWhitespace()) i++
            val value: String
            if (body.startsWith(quoteToken, i)) {
                i += quoteToken.length
                val endIdx = body.indexOf(quoteToken, i)
                if (endIdx >= 0) {
                    value = body.substring(i, endIdx)
                    i = endIdx + quoteToken.length
                } else {
                    value = body.substring(i)
                    i = n
                }
            } else if (i < n && (body[i] == '"' || body[i] == '\'')) {
                val q = body[i++]
                val sb = StringBuilder()
                while (i < n) {
                    if (body[i] == '\\' && i + 1 < n) {
                        val esc = body[i + 1]
                        sb.append(
                            when (esc) {
                                'n' -> '\n'
                                't' -> '\t'
                                'r' -> '\r'
                                else -> esc
                            }
                        )
                        i += 2
                    } else if (body[i] == q) {
                        i++
                        break
                    } else {
                        sb.append(body[i++])
                    }
                }
                value = sb.toString()
            } else {
                var depth = 0
                val start = i
                while (i < n) {
                    when (body[i]) {
                        '{', '[' -> depth++
                        '}', ']' -> if (depth > 0) depth--
                        ',' -> if (depth == 0) break
                    }
                    i++
                }
                value = body.substring(start, i).trim()
            }
            if (key.isNotEmpty()) args[key] = value
        }
        return args
    }

    private fun parseSingleToolBody(body: String, rawBlock: String): ParsedToolCall? {
        // 0. Try Gemma 4 native syntax: call:name{key:<|"|>val<|"|>, ...}
        val gemmaMatch = gemmaNativeCallRegex.find(body)
        if (gemmaMatch != null) {
            val name = gemmaMatch.groupValues[1].trim()
            val argsBody = gemmaMatch.groupValues[2]
            if (name.isNotEmpty()) {
                return ParsedToolCall(name, parseGemmaNativeArgs(argsBody), rawBlock)
            }
        }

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
                put("result", res.resultSummary.take(3600))
            }
            "<tool_response>\n$payload\n</tool_response>"
        }
        when (template) {
            ChatTemplate.LLAMA3 -> {
                sb.append("<|start_header_id|>ipython<|end_header_id|>\n\n")
                sb.append(body)
                sb.append("<|eot_id|>")
            }
            ChatTemplate.GEMMA4 -> {
                results.forEach { res ->
                    val safeSummary = res.resultSummary.take(3600).replace("<|\"|>", "\"")
                    sb.append("<|tool_response>response:${res.toolName}{value:<|\"|>$safeSummary<|\"|>}<tool_response|>")
                }
            }
            ChatTemplate.CHATML -> {
                sb.append("<|im_start|>user\n")
                sb.append(body)
                sb.append("<|im_end|>\n")
            }
        }
        return sb.toString()
    }

    suspend fun executeToolCall(
        call: ParsedToolCall,
        searchEngine: WebSearchEngine,
        searchConfig: SearchConfig,
        context: Context? = null,
        db: BlueOceanDb? = null,
        activeThreadId: Long? = null
    ): ToolExecutionResult {
        val normalizedName = call.name.lowercase(Locale.US).trim()
        return when (normalizedName) {
            "get_tools", "list_tools", "tools_list" -> {
                val cat = call.arguments["category"].orEmpty().ifBlank { "all" }
                val schemas = formatToolsForCategory(
                    category = cat,
                    includeScreenTools = true,
                    enableMemoryTools = db != null,
                    enableDeviceTools = true,
                    chatTemplate = ChatTemplate.GEMMA4
                )
                ToolExecutionResult(call.name, schemas)
            }
            "web_search", "search_web", "search", "deep_research" -> {
                val q = call.arguments["query"].orEmpty().ifBlank { call.arguments["q"].orEmpty() }.trim()
                val type = call.arguments["type"].orEmpty().lowercase(Locale.US)
                if (q.isBlank()) {
                    ToolExecutionResult(call.name, "Error: query parameter is required.")
                } else {
                    val isDeep = normalizedName == "deep_research" || type == "deep"
                    val outcome = if (isDeep) {
                        val expandedQueries = listOf(
                            q,
                            "$q timeline facts details",
                            "$q primary sources report analysis",
                            "$q latest updates 2025 2026"
                        )
                        searchEngine.deepResearch(expandedQueries, searchConfig.copy(maxResults = 12), maxTotalSources = 12)
                    } else {
                        searchEngine.searchAndFetch(
                            query = q,
                            config = searchConfig,
                            prePlanned = true,
                            isTimeSensitiveOverride = type == "news" || WebSearchEngine.isTimeSensitiveQuery(q),
                            isPhotoOverride = type == "images" || type == "image" || WebSearchEngine.isPhotoQuery(q)
                        )
                    }
                    val maxShow = if (isDeep) 10 else 5
                    val snippetCap = if (isDeep) 380 else 460
                    val summary = if (outcome.sources.isEmpty() && outcome.photos.isEmpty()) {
                        "No live web results found for \"$q\" (${outcome.failureReason ?: "offline or blocked"})."
                    } else {
                        buildString {
                            if (outcome.sources.isNotEmpty()) {
                                outcome.sources.take(maxShow).forEach { s ->
                                    append("[${s.index}] ${s.title} (${s.domain})\n")
                                    append(s.fullText.ifBlank { s.snippet }.take(snippetCap)).append("\n\n")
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
                            resultSummary = "Title: ${page.first}\n\n${page.second.take(2600)}",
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

            // ---- Apple-Intelligence-Style On-Device Phone Tools ----
            "device_info", "get_time", "current_time", "phone_status" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val res = DeviceToolsEngine.getDeviceInfo(context)
                    ToolExecutionResult(call.name, res.summary)
                }
            }

            "search_photos", "find_photos", "list_photos" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val q = call.arguments["query"].orEmpty().ifBlank { call.arguments["q"].orEmpty() }
                    val limit = call.arguments["limit"]?.toIntOrNull()?.coerceIn(1, 12) ?: 6
                    val res = DeviceToolsEngine.searchPhotos(context, q, limit, db = db)
                    ToolExecutionResult(call.name, res.summary, missingPermission = res.missingPermission)
                }
            }

            "inspect_photo", "read_photo", "analyze_photo" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val uri = call.arguments["uri"].orEmpty()
                    val q = call.arguments["query"].orEmpty()
                    val res = DeviceToolsEngine.inspectPhoto(context, uri, q)
                    ToolExecutionResult(call.name, res.summary, missingPermission = res.missingPermission)
                }
            }

            "calendar_events", "get_calendar", "read_calendar" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val days = call.arguments["days"]?.toIntOrNull() ?: 7
                    val q = call.arguments["query"].orEmpty()
                    val res = DeviceToolsEngine.readCalendarEvents(context, days, q)
                    ToolExecutionResult(call.name, res.summary, missingPermission = res.missingPermission)
                }
            }

            "contacts_lookup", "find_contact", "search_contacts" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val q = call.arguments["query"].orEmpty().ifBlank { call.arguments["name"].orEmpty() }
                    val res = DeviceToolsEngine.lookupContacts(context, q)
                    ToolExecutionResult(call.name, res.summary, missingPermission = res.missingPermission)
                }
            }

            "device_action", "set_alarm", "set_timer" -> {
                if (context == null) {
                    ToolExecutionResult(call.name, "Device context unavailable.")
                } else {
                    val act = if (normalizedName == "device_action") call.arguments["action"].orEmpty() else normalizedName
                    val parsedSecs = parseFlexibleSeconds(
                        secondsRaw = call.arguments["seconds"] ?: call.arguments["duration"],
                        minutesRaw = call.arguments["minutes"],
                        hoursRaw = call.arguments["hours"]
                    )
                    val (parsedHour, parsedMin) = parseFlexibleAlarmTime(
                        hourRaw = call.arguments["hour"],
                        minuteRaw = call.arguments["minute"],
                        timeRaw = call.arguments["time"]
                    )
                    val res = DeviceToolsEngine.performDeviceAction(
                        context = context,
                        action = act,
                        target = call.arguments["target"].orEmpty()
                            .ifBlank { call.arguments["app_name"].orEmpty() }
                            .ifBlank { call.arguments["app"].orEmpty() },
                        hour = parsedHour,
                        minute = parsedMin,
                        seconds = parsedSecs,
                        label = call.arguments["label"].orEmpty().ifBlank { call.arguments["message"].orEmpty() }
                    )
                    ToolExecutionResult(call.name, res.summary, missingPermission = res.missingPermission)
                }
            }

            // ---- Persistent User Memory Tools ----
            "save_memory", "remember", "add_memory" -> {
                if (db == null) {
                    ToolExecutionResult(call.name, "Memory storage unavailable.")
                } else {
                    val itemsRaw = call.arguments["items"].orEmpty().trim()
                    val toSave = mutableListOf<Pair<String, String?>>()
                    if (itemsRaw.startsWith("[")) {
                        runCatching {
                            val arr = JSONArray(itemsRaw)
                            for (i in 0 until arr.length().coerceAtMost(20)) {
                                when (val el = arr.get(i)) {
                                    is JSONObject -> {
                                        val c = el.optString("content").trim()
                                        val cat = el.optString("category").takeIf { it.isNotBlank() }
                                        if (c.isNotBlank()) toSave += c to cat
                                    }
                                    is String -> if (el.isNotBlank()) toSave += el.trim() to null
                                }
                            }
                        }
                    }
                    if (toSave.isEmpty()) {
                        val single = call.arguments["content"].orEmpty()
                            .ifBlank { call.arguments["memory"].orEmpty() }
                            .ifBlank { call.arguments["fact"].orEmpty() }
                            .trim()
                        val cat = call.arguments["category"]?.takeIf { it.isNotBlank() }
                        if (single.isNotBlank()) toSave += single to cat
                    }
                    if (toSave.isEmpty()) {
                        ToolExecutionResult(call.name, "Error: content or items parameter is required.")
                    } else {
                        val saved = mutableListOf<String>()
                        val events = mutableListOf<String>()
                        var skipped = 0
                        for ((content, cat) in toSave) {
                            when (val out = db.saveMemory(content, cat, isPinned = cat == "instructions" || cat == "profile", source = "chat", sourceChatId = activeThreadId)) {
                                is MemorySaveOutcome.Saved -> {
                                    saved += "[${out.memory.id}] (${out.memory.category}) ${out.memory.content}"
                                    events += "Saved: ${out.memory.content}"
                                }
                                is MemorySaveOutcome.AlreadyExists -> skipped++
                                is MemorySaveOutcome.SimilarExists -> {
                                    saved += "Similar already exists [${out.existing.id}]: ${out.existing.content}"
                                }
                                is MemorySaveOutcome.Rejected -> skipped++
                            }
                        }
                        val msg = buildString {
                            if (events.isNotEmpty()) append("Saved ${events.size} memory item(s): ${saved.joinToString("; ")}")
                            else append("No new memories saved.")
                            if (skipped > 0) append(" ($skipped duplicate/skipped)")
                        }
                        ToolExecutionResult(call.name, msg, memoryEvents = events)
                    }
                }
            }

            "update_memory" -> {
                if (db == null) {
                    ToolExecutionResult(call.name, "Memory storage unavailable.")
                } else {
                    val id = call.arguments["id"]?.toLongOrNull()
                    val content = (call.arguments["content"] ?: call.arguments["fact"] ?: call.arguments["text"]).orEmpty().trim()
                    val cat = call.arguments["category"]?.takeIf { it.isNotBlank() }
                    if (id == null || content.isBlank()) {
                        ToolExecutionResult(call.name, "Error: numeric id and content are required.")
                    } else if (db.updateMemory(id, newContent = content, newCategory = cat)) {
                        ToolExecutionResult(call.name, "Updated memory [$id]: $content", memoryEvents = listOf("Updated: $content"))
                    } else {
                        ToolExecutionResult(call.name, "Memory [$id] not found.")
                    }
                }
            }

            "delete_memory", "forget_memory" -> {
                if (db == null) {
                    ToolExecutionResult(call.name, "Memory storage unavailable.")
                } else {
                    val id = call.arguments["id"]?.toLongOrNull()
                    if (id == null) {
                        ToolExecutionResult(call.name, "Error: numeric id is required.")
                    } else if (db.deleteMemory(id)) {
                        ToolExecutionResult(call.name, "Deleted memory [$id].", memoryEvents = listOf("Removed memory #$id"))
                    } else {
                        ToolExecutionResult(call.name, "Memory [$id] not found.")
                    }
                }
            }

            "list_memories", "search_memories" -> {
                if (db == null) {
                    ToolExecutionResult(call.name, "Memory storage unavailable.")
                } else {
                    val q = call.arguments["query"].orEmpty().trim()
                    val list = if (q.isBlank()) db.listMemories(limit = 30) else db.searchMemories(q, limit = 20)
                    val summary = if (list.isEmpty()) {
                        "No saved memories found${if (q.isNotBlank()) " matching \"$q\"" else ""}."
                    } else {
                        list.joinToString("\n") { m -> "[${m.id}] (${m.category}) ${m.content}" }
                    }
                    ToolExecutionResult(call.name, summary)
                }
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

            "create_calendar_event", "add_calendar_event" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val title = call.arguments["title"] ?: call.arguments["summary"] ?: ""
                val startRaw = call.arguments["start_epoch_ms"]
                    ?: call.arguments["start_time"]
                    ?: call.arguments["date_time"]
                    ?: call.arguments["datetime"]
                    ?: ""
                val startMs = parseFlexibleEpochMs(startRaw) ?: (System.currentTimeMillis() + 3_600_000L)
                val endMs = call.arguments["end_epoch_ms"]?.toLongOrNull()
                    ?: parseFlexibleEpochMs(call.arguments["end_time"].orEmpty())
                    ?: (startMs + 3_600_000L)
                val loc = call.arguments["location"] ?: ""
                val desc = call.arguments["description"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.createCalendarEvent(context, title, startMs, endMs, loc, desc)
                ToolExecutionResult(normalizedName, res.summary, missingPermission = res.missingPermission)
            }
            "make_phone_call", "call_contact", "call_phone", "dial_phone", "call" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val target = call.arguments["target"] ?: call.arguments["contact"] ?: call.arguments["name"] ?: call.arguments["number"] ?: call.arguments["phone"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.makePhoneCall(context, target)
                ToolExecutionResult(normalizedName, res.summary, missingPermission = res.missingPermission)
            }
            "draft_sms", "compose_sms", "send_sms", "text_contact" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val to = call.arguments["to"] ?: call.arguments["recipient"] ?: call.arguments["contact"] ?: call.arguments["phone"] ?: ""
                val body = call.arguments["body"] ?: call.arguments["message"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.draftSmsIntent(context, to, body)
                ToolExecutionResult(normalizedName, res.summary, missingPermission = res.missingPermission)
            }
            "draft_email", "compose_email", "send_email" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val to = call.arguments["to"] ?: call.arguments["recipient"] ?: call.arguments["contact"] ?: ""
                val subj = call.arguments["subject"] ?: ""
                val body = call.arguments["body"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.draftEmailIntent(context, to, subj, body)
                ToolExecutionResult(normalizedName, res.summary, missingPermission = res.missingPermission)
            }
            "navigate_to", "directions", "maps_navigate" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val dest = call.arguments["destination"] ?: call.arguments["address"] ?: call.arguments["place"] ?: call.arguments["query"] ?: ""
                val mode = call.arguments["mode"] ?: "driving"
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.navigateTo(context, dest, mode)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "open_app", "launch_app" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val appName = call.arguments["app_name"] ?: call.arguments["app"] ?: call.arguments["target"] ?: call.arguments["name"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.performDeviceAction(context, "open_app", target = appName)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "toggle_flashlight", "set_flashlight", "flashlight", "torch" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val desiredOn = parseOptionalBooleanState(call.arguments)
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.toggleFlashlight(context, desiredOn)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "control_media", "media_control" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val cmd = call.arguments["command"] ?: call.arguments["action"] ?: "play_pause"
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.controlMedia(context, cmd)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "set_volume", "adjust_volume", "volume" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val stream = call.arguments["stream"] ?: "media"
                val pct = call.arguments["percent"]?.toIntOrNull() ?: call.arguments["level"]?.toIntOrNull()
                val dir = call.arguments["direction"] ?: call.arguments["action"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.setVolume(context, stream, pct, dir)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "open_system_settings", "open_settings", "settings" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val sec = call.arguments["section"] ?: call.arguments["target"] ?: "main"
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.openSystemSettings(context, sec)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "create_reminder", "set_reminder" -> {
                if (context == null) return ToolExecutionResult(normalizedName, "Context unavailable.")
                val title = call.arguments["title"] ?: call.arguments["text"] ?: ""
                val mins = call.arguments["minutes"]?.toLongOrNull() ?: call.arguments["delay_minutes"]?.toLongOrNull() ?: 30L
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.createReminder(context, title, mins)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "read_notifications", "recent_notifications", "missed_messages" -> {
                val q = call.arguments["query"] ?: ""
                val res = com.blueocean.ai.assistant.DeviceToolsEngine.readRecentNotifications(q)
                ToolExecutionResult(normalizedName, res.summary)
            }
            "screen_action", "phone_action" -> {
                val actionName = call.arguments["action"].orEmpty().lowercase(Locale.US).trim()
                val target = call.arguments["target"].orEmpty().trim()
                val text = call.arguments["text"].orEmpty().trim()
                val nodeId = call.arguments["node_id"]?.trim()?.toIntOrNull()
                val mapped: ScreenAction? = when (actionName) {
                    "read_screen", "observe", "inspect_screen" -> ScreenAction.ReadScreen
                    "describe_image", "inspect_image" -> ScreenAction.InspectScreenImage(nodeId)
                    "tap", "click", "press" -> when {
                        nodeId != null -> ScreenAction.ClickNode(nodeId)
                        target.ifBlank { text }.isNotBlank() -> ScreenAction.ClickText(target.ifBlank { text })
                        else -> null
                    }
                    "long_press", "long_click" -> {
                        val resolvedLabel = target.ifBlank { text }.ifBlank {
                            nodeId?.let { id ->
                                ScreenInteractionBridge.captureVisibleNodeBoxes()
                                    .firstOrNull { it.index == id }?.text?.trim()
                            }.orEmpty()
                        }
                        resolvedLabel.takeIf { it.isNotBlank() }?.let { ScreenAction.LongClickText(it) }
                    }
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
                } else if (!ScreenInteractionBridge.isConnected()) {
                    ToolExecutionResult(
                        toolName = call.name,
                        resultSummary = "BlueOcean Screen Agent is not enabled in Android Accessibility Settings yet.",
                        proposedScreenAction = mapped
                    )
                } else if (ScreenInteractionBridge.isSensitiveAction(mapped)) {
                    ToolExecutionResult(
                        toolName = call.name,
                        resultSummary = "Sensitive screen action queued for user confirmation: $actionName ${target.ifBlank { text }}".trim(),
                        proposedScreenAction = mapped
                    )
                } else if (mapped is ScreenAction.InspectScreenImage) {
                    val bmp = suspendCancellableCoroutine<android.graphics.Bitmap?> { cont ->
                        ScreenInteractionBridge.captureScreenBitmap { b ->
                            if (cont.isActive) cont.resume(b)
                        }
                    }
                    val summary = if (bmp == null) {
                        "Could not capture current screen image."
                    } else {
                        val softBmp = if (bmp.config == android.graphics.Bitmap.Config.HARDWARE) {
                            bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                        } else {
                            bmp
                        }
                        try {
                            if (softBmp == null) {
                                "Could not copy captured screen image."
                            } else {
                                val crop = mapped.nodeId?.let { id ->
                                    val box = ScreenInteractionBridge.captureVisibleNodeBoxes().firstOrNull { it.index == id }
                                    if (box != null && softBmp.width > 0 && softBmp.height > 0) {
                                        val x = box.left.coerceIn(0, softBmp.width - 1)
                                        val y = box.top.coerceIn(0, softBmp.height - 1)
                                        val w = (box.right - x).coerceIn(1, softBmp.width - x)
                                        val h = (box.bottom - y).coerceIn(1, softBmp.height - y)
                                        android.graphics.Bitmap.createBitmap(softBmp, x, y, w, h)
                                    } else null
                                }
                                try {
                                    DeviceToolsEngine.analyzeBitmapLive(crop ?: softBmp)
                                        .ifBlank { "No recognizable objects or text detected in the screen image." }
                                } finally {
                                    if (crop != null && crop !== softBmp && !crop.isRecycled) crop.recycle()
                                }
                            }
                        } finally {
                            if (softBmp != null && softBmp !== bmp && !softBmp.isRecycled) softBmp.recycle()
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                    ToolExecutionResult(call.name, summary)
                } else {
                    val (ok, msg) = ScreenInteractionBridge.executeAction(mapped)
                    if (ok && mapped !is ScreenAction.ReadScreen && mapped !is ScreenAction.CopyText) {
                        ScreenInteractionBridge.awaitWindowSettle(650L)
                        val tree = ScreenInteractionBridge.captureIndexedScreenTree(65)
                        val combined = if (tree.isNotBlank()) "$msg\n\nUpdated Screen:\n$tree" else msg
                        ToolExecutionResult(call.name, combined)
                    } else {
                        ToolExecutionResult(call.name, msg)
                    }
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
                ')' -> if (--parens < 0) return "Unmatched closing ')'"
                '{' -> braces++
                '}' -> if (--braces < 0) return "Unmatched closing '}'"
                '[' -> brackets++
                ']' -> if (--brackets < 0) return "Unmatched closing ']'"
            }
        }
        return when {
            parens != 0 -> "Unclosed '(' ($parens remaining)"
            braces != 0 -> "Unclosed '{' ($braces remaining)"
            brackets != 0 -> "Unclosed '[' ($brackets remaining)"
            else -> null
        }
    }

    /**
     * Zero-latency deterministic fast-path router for unambiguous Android phone commands.
     * Guarantees 100% reliability on core phone control (call, text, timer, alarm, flashlight,
     * open app, media, volume, settings, navigation) without relying on a 2B model to emit JSON.
     */
    fun tryFastPathDeviceCommand(userQuery: String): ParsedToolCall? {
        val q = userQuery.trim().replace(WAKE_PREFIX_REGEX, "").trim()
        if (q.isBlank() || q.length > 140) return null
        val lower = q.lowercase(Locale.US).trimEnd('.', '!', '?')

        // 1. Flashlight on/off
        FLASH_TOGGLE_REGEX.matchEntire(lower)?.let { m ->
            return ParsedToolCall(
                name = "toggle_flashlight",
                arguments = mapOf("enabled" to (m.groupValues[1] == "on").toString()),
                rawBlock = ""
            )
        }
        FLASH_SHORT_REGEX.matchEntire(lower)?.let { m ->
            return ParsedToolCall(
                name = "toggle_flashlight",
                arguments = mapOf("enabled" to (m.groupValues[1] == "on").toString()),
                rawBlock = ""
            )
        }

        // 2. Media controls
        when (lower) {
            "pause music", "pause the music", "pause playback", "pause audio", "pause song" ->
                return ParsedToolCall("control_media", mapOf("command" to "pause"), "")
            "play music", "resume music", "resume playback", "resume the music" ->
                return ParsedToolCall("control_media", mapOf("command" to "play"), "")
            "next song", "skip song", "skip track", "next track" ->
                return ParsedToolCall("control_media", mapOf("command" to "next"), "")
            "previous song", "prev song", "previous track", "last song" ->
                return ParsedToolCall("control_media", mapOf("command" to "previous"), "")
            "stop music", "stop playback" ->
                return ParsedToolCall("control_media", mapOf("command" to "stop"), "")
        }

        // 3. Volume controls
        VOLUME_SET_REGEX.matchEntire(lower)?.let { m ->
            val stream = m.groupValues[1].ifBlank { "media" }
            val pct = m.groupValues[2].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return ParsedToolCall("set_volume", mapOf("stream" to stream, "percent" to pct.toString()), "")
        }
        VOLUME_STEP_REGEX.matchEntire(lower)?.let { m ->
            val stream = m.groupValues[1].ifBlank { "media" }
            return ParsedToolCall("set_volume", mapOf("stream" to stream, "direction" to m.groupValues[2]), "")
        }
        if (lower == "mute volume" || lower == "mute media" || lower == "mute phone") {
            return ParsedToolCall("set_volume", mapOf("stream" to if (lower.contains("phone")) "ring" else "media", "direction" to "mute"), "")
        }

        // 4. Timer ("set a 5 minute timer", "set timer for 90 seconds")
        TIMER_BEFORE_REGEX.matchEntire(lower)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return null
            val unit = m.groupValues[2]
            val secs = when {
                unit.startsWith("h") -> n * 3600
                unit.startsWith("m") -> n * 60
                else -> n
            }
            val label = m.groupValues[3].trim()
            return ParsedToolCall("device_action", mapOf("action" to "set_timer", "seconds" to secs.toString(), "label" to label), "")
        }
        TIMER_FOR_REGEX.matchEntire(lower)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return null
            val unit = m.groupValues[2]
            val secs = when {
                unit.startsWith("h") -> n * 3600
                unit.startsWith("m") -> n * 60
                else -> n
            }
            val label = m.groupValues[3].trim()
            return ParsedToolCall("device_action", mapOf("action" to "set_timer", "seconds" to secs.toString(), "label" to label), "")
        }

        // 5. Alarm ("set an alarm for 7am", "set alarm for 6:30 pm")
        ALARM_SET_REGEX.matchEntire(lower)?.let { m ->
            var h = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val ampm = m.groupValues[3]
            if (ampm == "pm" && h in 1..11) h += 12
            if (ampm == "am" && h == 12) h = 0
            if (h !in 0..23 || min !in 0..59) return null
            val label = m.groupValues[4].trim()
            return ParsedToolCall("device_action", mapOf("action" to "set_alarm", "hour" to h.toString(), "minute" to min.toString(), "label" to label), "")
        }

        // 6. Phone call ("call Mom", "dial 555-1234", "phone Dad")
        CALL_PHONE_REGEX.matchEntire(q.trimEnd('.', '!', '?'))?.let { m ->
            val target = m.groupValues[1].trim()
            val lowerTarget = target.lowercase(Locale.US)
            val blocked = setOf("me", "it", "this", "that", "back", "attention", "a function", "the api", "a doctor", "an ambulance", "911", "of duty")
            val startsWithArticle = lowerTarget.startsWith("a ") || lowerTarget.startsWith("an ") || lowerTarget.startsWith("the ") || lowerTarget.startsWith("me ") || lowerTarget.startsWith("of ")
            if (lowerTarget !in blocked && !startsWithArticle) {
                return ParsedToolCall("make_phone_call", mapOf("target" to target), "")
            }
        }

        // 7. Text / SMS ("text Sarah I'll be there in 10")
        SMS_SEND_REGEX.matchEntire(q)?.let { m ->
            val recipient = m.groupValues[1].trim()
            val body = m.groupValues[2].trim()
            if (recipient.lowercase(Locale.US) !in setOf("me", "format", "editor", "file", "box", "block", "from", "to", "in", "on", "of", "for", "with")) {
                return ParsedToolCall("draft_sms", mapOf("to" to recipient, "body" to body), "")
            }
        }

        // 8. Navigate ("navigate to nearest gas station", "directions to Target")
        NAVIGATE_REGEX.matchEntire(q.trimEnd('.', '!', '?'))?.let { m ->
            return ParsedToolCall("navigate_to", mapOf("destination" to m.groupValues[1].trim(), "mode" to "driving"), "")
        }

        // 9. System settings ("open bluetooth settings", "open wifi settings")
        SETTINGS_OPEN_REGEX.matchEntire(lower)?.let { m ->
            return ParsedToolCall("open_system_settings", mapOf("section" to m.groupValues[1]), "")
        }

        // 10. Open app ("open Spotify", "launch YouTube")
        APP_OPEN_REGEX.matchEntire(q.trimEnd('.', '!', '?'))?.let { m ->
            val app = m.groupValues[1].trim()
            val lowerApp = app.lowercase(Locale.US)
            val blockedApp = setOf("it", "this", "that", "a", "the", "new chat", "file", "a file", "the file", "door", "the door")
            val startsWithArticle = lowerApp.startsWith("a ") || lowerApp.startsWith("an ") || lowerApp.startsWith("the ") || lowerApp.startsWith("my ")
            if (!lowerApp.endsWith("settings") && lowerApp !in blockedApp && !startsWithArticle) {
                return ParsedToolCall("device_action", mapOf("action" to "open_app", "target" to app), "")
            }
        }

        return null
    }

    internal fun parseFlexibleEpochMs(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return null
        trimmed.toLongOrNull()?.let { num ->
            return if (num > 1_000_000_000_000L) num else if (num > 1_000_000_000L) num * 1000L else null
        }
        val zone = java.time.ZoneId.systemDefault()
        runCatching {
            return java.time.Instant.parse(trimmed).toEpochMilli()
        }
        runCatching {
            return java.time.OffsetDateTime.parse(trimmed.replace(' ', 'T')).toInstant().toEpochMilli()
        }
        runCatching {
            return java.time.LocalDateTime.parse(trimmed.replace(' ', 'T')).atZone(zone).toInstant().toEpochMilli()
        }
        runCatching {
            return java.time.LocalDate.parse(trimmed).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        }
        val isTomorrow = trimmed.contains("tomorrow", ignoreCase = true)
        val timeMatch = FLEX_TIME_REGEX.find(trimmed)
        if (timeMatch != null) {
            var hour = timeMatch.groupValues[1].toIntOrNull() ?: return null
            val min = timeMatch.groupValues[2].toIntOrNull() ?: 0
            val ampm = timeMatch.groupValues[3].lowercase(Locale.US)
            if (ampm == "pm" && hour in 1..11) hour += 12
            if (ampm == "am" && hour == 12) hour = 0
            if (hour in 0..23 && min in 0..59) {
                var date = java.time.LocalDate.now(zone)
                if (isTomorrow) date = date.plusDays(1)
                var dt = date.atTime(hour, min).atZone(zone)
                if (!isTomorrow && dt.toInstant().toEpochMilli() < System.currentTimeMillis() - 60_000L) {
                    dt = dt.plusDays(1)
                }
                return dt.toInstant().toEpochMilli()
            }
        }
        return null
    }

    /**
     * Parses a boolean/on-off argument across all common LLM parameter names and negative synonyms.
     * Returns null when no explicit state was provided so callers can flip real hardware state
     * instead of silently defaulting to true.
     */
    internal fun parseOptionalBooleanState(args: Map<String, String>): Boolean? {
        val keys = listOf("enabled", "state", "on", "enable", "active", "status", "value", "action", "mode", "turn_on")
        val raw = keys.firstNotNullOfOrNull { k -> args[k]?.trim()?.takeIf { it.isNotEmpty() } }
            ?: return null
        val lower = raw.lowercase(Locale.US)
        if (lower in setOf("false", "off", "0", "disable", "disabled", "no", "stop", "close", "turn_off", "shut_off", "f", "down")) {
            return false
        }
        if (lower in setOf("true", "on", "1", "enable", "enabled", "yes", "start", "open", "turn_on", "t", "up")) {
            return true
        }
        if (lower.contains("off") || lower.contains("false") || lower.contains("disable")) return false
        if (lower.contains("on") || lower.contains("true") || lower.contains("enable")) return true
        return null
    }

    internal fun parseFlexibleSeconds(secondsRaw: String?, minutesRaw: String?, hoursRaw: String?): Int? {
        fun parseNum(raw: String?, defaultMultiplier: Double = 1.0): Double? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim().lowercase(Locale.US)
            val matches = FLEX_DURATION_UNIT_REGEX.findAll(cleaned).toList()
            if (matches.isEmpty()) return cleaned.toDoubleOrNull()?.times(defaultMultiplier)
            var sum = 0.0
            var matched = false
            for (m in matches) {
                val v = m.groupValues[1].toDoubleOrNull() ?: continue
                val unit = m.groupValues[2]
                sum += when {
                    unit.startsWith("h") -> v * 3600.0
                    unit.startsWith("m") -> v * 60.0
                    unit.startsWith("s") -> v
                    else -> v * defaultMultiplier
                }
                matched = true
            }
            return if (matched) sum else null
        }
        var total = 0.0
        var any = false
        parseNum(secondsRaw, 1.0)?.let { total += it; any = true }
        parseNum(minutesRaw, 60.0)?.let { total += it; any = true }
        parseNum(hoursRaw, 3600.0)?.let { total += it; any = true }
        return if (any && total > 0.0) kotlin.math.round(total).toInt().coerceIn(1, 86400) else null
    }

    internal fun parseFlexibleAlarmTime(hourRaw: String?, minuteRaw: String?, timeRaw: String?): Pair<Int?, Int?> {
        val hDirect = hourRaw?.trim()?.toDoubleOrNull()?.toInt()
        val mDirect = minuteRaw?.trim()?.toDoubleOrNull()?.toInt()
        if (hDirect != null) return hDirect to (mDirect ?: 0)
        if (!timeRaw.isNullOrBlank()) {
            val m = FLEX_TIME_REGEX.find(timeRaw.trim())
            if (m != null) {
                var h = m.groupValues[1].toIntOrNull() ?: return null to null
                val min = m.groupValues[2].toIntOrNull() ?: 0
                val ampm = m.groupValues[3].lowercase(Locale.US)
                if (ampm == "pm" && h in 1..11) h += 12
                if (ampm == "am" && h == 12) h = 0
                return h to min
            }
        }
        return null to null
    }

}
