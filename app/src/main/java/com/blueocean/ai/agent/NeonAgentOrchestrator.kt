package com.blueocean.ai.agent

import com.blueocean.ai.data.AgentTaskStatus

sealed class NeonCommand {
    data class StandardAsk(val prompt: String) : NeonCommand()
    data class Plan(val objective: String) : NeonCommand()
    data class Swarm(val objective: String) : NeonCommand()
    data class Goal(val objective: String) : NeonCommand()
    data class Gauntlet(val objective: String, val maxCycles: Int = 6) : NeonCommand()
    data class Learn(val rule: String) : NeonCommand()
    data class Schedule(val description: String) : NeonCommand()
    data class LocalCalc(val expression: String) : NeonCommand()
}

sealed class ProjectSteeringIntent {
    data object Status : ProjectSteeringIntent()
    data class Edit(val directive: String) : ProjectSteeringIntent()
    data object ShowPreview : ProjectSteeringIntent()
    data object HidePreview : ProjectSteeringIntent()
    data object Pause : ProjectSteeringIntent()
    data object Resume : ProjectSteeringIntent()
    data object StopProject : ProjectSteeringIntent()
}

data class PlannedSubTask(
    val title: String,
    val role: String,
    val initialStatus: AgentTaskStatus
)

/**
 * Local agent command router & voice/chat steering intent parser:
 * parses /plan, /swarm, /goal, /gauntlet (plus natural-language gauntlet/overnight audit requests),
 * /learn, /schedule, sandboxed math/calc expressions, and live voice/chat steering for running projects.
 */
object NeonAgentOrchestrator {

    private val gauntletIntentRegex = Regex(
        "\\b(gauntlet|guantlet|audit\\s+overnight|work\\s+overnight|loop\\s+and\\s+audit|keep\\s+auditing|self-audit\\s+loop|audit\\s+until\\s+verified)\\b",
        RegexOption.IGNORE_CASE
    )
    private val cycleCountRegex = Regex("(\\d{1,2})\\s*(cycles?|loops?|rounds?|passes?)", RegexOption.IGNORE_CASE)

    private val stopProjectRegex = Regex(
        "\\b(stop|cancel|abort|kill|end)\\s+(the\\s+)?(project|gauntlet|build|task|loop|job)\\b",
        RegexOption.IGNORE_CASE
    )
    private val pauseProjectRegex = Regex(
        "\\b(pause|freeze|hold\\s+on)\\s+(the\\s+)?(project|gauntlet|build|task|loop)\\b|^\\s*pause\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val resumeProjectRegex = Regex(
        "\\b(resume|unpause|pick\\s+up|keep\\s+going\\s+on)\\s+(the\\s+)?(project|gauntlet|build|task|loop)\\b|^\\s*resume\\s*$",
        RegexOption.IGNORE_CASE
    )
    private val hidePreviewRegex = Regex(
        "\\b(hide|close|dismiss|minimize|collapse|put\\s+away)\\s+(?:the\\s+)?(it|that|preview|code|file|photos?|images?|sheet|workspace)\\b",
        RegexOption.IGNORE_CASE
    )
    private val topicalMediaRequestRegex = Regex(
        "\\b(live|latest|recent|current|breaking|new|news)\\s+(photos?|pictures?|images?|pics?)\\b|\\b(photos?|pictures?|images?|pics?)\\s+(of|from|for|about)\\s+\\w{2,}",
        RegexOption.IGNORE_CASE
    )
    private val showPreviewRegex = Regex(
        "\\b(show\\s+me|pull\\s+up|let\\s+me\\s+see|bring\\s+up|display|view|preview)\\b.{0,34}\\b(what\\s+you'?re\\s+working\\s+on|working\\s+on|progress|preview|code|file|draft|artifact|workspace|output|photo|image|it)\\b",
        RegexOption.IGNORE_CASE
    )
    private val statusRegex = Regex(
        "\\b(how('?s|\\s+is)\\s+(it|the\\s+project|that|the\\s+build)\\s+(going|coming|looking|doing)|what('?s|\\s+is)\\s+the\\s+status|status\\s+update|progress\\s+check|where\\s+are\\s+you\\s+(at|with)|are\\s+you\\s+done(\\s+yet)?|what\\s+are\\s+you\\s+working\\s+on)\\b",
        RegexOption.IGNORE_CASE
    )
    private val strictEditLeadRegex = Regex(
        "^(?:change|update|switch|add|remove|replace|rename|fix|adjust|tweak|refactor|skip|make\\s+(?:it|the|that)|set\\s+(?:it|the|that)|turn\\s+(?:it|the|that)|use\\s+(?:a\\s+|the\\s+)?(?:dark|light|blue|red|green|black|white|modern|minimal|kotlin|python|json|csv|html|bigger|smaller|shorter|longer)|include\\s+(?:a|the|more)|put\\s+(?:a|the))\\b.{2,}",
        RegexOption.IGNORE_CASE
    )
    private val projectTargetHintRegex = Regex(
        "\\b(project|build|draft|code|file|app|page|screen|ui|layout|theme|color|colour|font|header|footer|button|chart|table|section|script|output|it|that)\\b",
        RegexOption.IGNORE_CASE
    )
    private val generalQuestionStartRegex = Regex(
        "^(?:who|what|when|where|why|how|is\\s+there|are\\s+there|do\\s+you|did\\s+|does\\s+|search\\s+|find\\s+|look\\s+up|tell\\s+me|explain|give\\s+me\\s+(?:a\\s+|the\\s+)?(?:weather|news|score|update|time|joke|summary|fact)|make\\s+me\\s+laugh)\\b",
        RegexOption.IGNORE_CASE
    )
    private val steeringFillerPrefix = Regex(
        "^(actually|hey|blueocean|oh|also|ok|okay|please|can\\s+you|could\\s+you)[,\\s.]+",
        RegexOption.IGNORE_CASE
    )

    /**
     * Deterministic voice/chat steering parser for active background agentic projects
     * and live workspace previews (no extra UI buttons required).
     */
    fun parseSteeringIntent(
        rawInput: String,
        hasActiveProject: Boolean,
        hasPreviewableContent: Boolean = hasActiveProject
    ): ProjectSteeringIntent? {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return null

        if (hasPreviewableContent && hidePreviewRegex.containsMatchIn(trimmed)) {
            return ProjectSteeringIntent.HidePreview
        }
        // Never hijack topical live photo lookups ("pull up live photos of [event]") as ShowPreview
        if (topicalMediaRequestRegex.containsMatchIn(trimmed)) {
            return null
        }
        if (hasPreviewableContent && showPreviewRegex.containsMatchIn(trimmed)) {
            return ProjectSteeringIntent.ShowPreview
        }
        if (!hasActiveProject) return null

        if (stopProjectRegex.containsMatchIn(trimmed)) return ProjectSteeringIntent.StopProject
        if (pauseProjectRegex.containsMatchIn(trimmed)) return ProjectSteeringIntent.Pause
        if (resumeProjectRegex.containsMatchIn(trimmed)) return ProjectSteeringIntent.Resume
        if (statusRegex.containsMatchIn(trimmed)) return ProjectSteeringIntent.Status

        var cleaned = trimmed
        repeat(3) { cleaned = steeringFillerPrefix.replace(cleaned, "").trim() }
        if (cleaned.length >= 5 &&
            !generalQuestionStartRegex.containsMatchIn(trimmed) &&
            !generalQuestionStartRegex.containsMatchIn(cleaned) &&
            (strictEditLeadRegex.containsMatchIn(cleaned) ||
                (Regex("^(?:make|set|turn|use|give|put|include)\\b", RegexOption.IGNORE_CASE).containsMatchIn(cleaned) &&
                    projectTargetHintRegex.containsMatchIn(cleaned)))
        ) {
            return ProjectSteeringIntent.Edit(cleaned)
        }
        return null
    }

    /** True when the user is explicitly asking to pull up or see live photos/pictures of a topic or event. */
    fun isPhotoLookupIntent(rawInput: String): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return false
        return topicalMediaRequestRegex.containsMatchIn(trimmed) ||
            Regex("\\b(pull\\s+up|bring\\s+up|show\\s+me|find|get|grab|fetch)\\b.{0,24}\\b(photos?|pictures?|images?|pics?)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed)
    }

    fun parseCommand(rawInput: String): NeonCommand {
        val trimmed = rawInput.trim()
        return when {
            trimmed.startsWith("/gauntlet ", ignoreCase = true) || trimmed.startsWith("/guantlet ", ignoreCase = true) -> {
                val body = trimmed.substringAfter(' ').trim()
                val cycles = extractCycleCount(body)
                NeonCommand.Gauntlet(body, cycles)
            }
            trimmed.startsWith("/plan ", ignoreCase = true) ->
                NeonCommand.Plan(trimmed.substring(6).trim())
            trimmed.startsWith("/swarm ", ignoreCase = true) ->
                NeonCommand.Swarm(trimmed.substring(7).trim())
            trimmed.startsWith("/goal ", ignoreCase = true) ->
                NeonCommand.Goal(trimmed.substring(6).trim())
            trimmed.startsWith("/learn ", ignoreCase = true) ->
                NeonCommand.Learn(trimmed.substring(7).trim())
            trimmed.startsWith("/schedule ", ignoreCase = true) ->
                NeonCommand.Schedule(trimmed.substring(10).trim())
            trimmed.startsWith("/calc ", ignoreCase = true) ->
                NeonCommand.LocalCalc(trimmed.substring(6).trim())
            gauntletIntentRegex.containsMatchIn(trimmed) -> {
                val cycles = extractCycleCount(trimmed)
                NeonCommand.Gauntlet(trimmed, cycles)
            }
            isSwarmIntent(trimmed) -> NeonCommand.Swarm(trimmed)
            else -> NeonCommand.StandardAsk(trimmed)
        }
    }

    private fun extractCycleCount(text: String): Int {
        val m = cycleCountRegex.find(text)
        val parsed = m?.groupValues?.getOrNull(1)?.toIntOrNull()
        return (parsed ?: 6).coerceIn(2, 12)
    }

    fun buildGauntletSteps(objective: String, maxCycles: Int): List<PlannedSubTask> = listOf(
        PlannedSubTask(
            title = "Gauntlet Build: ${objective.take(64)}",
            role = "Architect · Pass 1",
            initialStatus = AgentTaskStatus.RUNNING
        ),
        PlannedSubTask(
            title = "Adversarial Audit & Remediation (up to $maxCycles cycles)",
            role = "Gauntlet Auditor",
            initialStatus = AgentTaskStatus.PENDING
        ),
        PlannedSubTask(
            title = "Final Verification & Deliverable Export",
            role = "Verifier · Strict",
            initialStatus = AgentTaskStatus.PENDING
        )
    )

    fun buildPlanSteps(objective: String): List<PlannedSubTask> = listOf(
        PlannedSubTask(
            title = "Approve execution plan for: $objective",
            role = "Approval Gate",
            initialStatus = AgentTaskStatus.NEEDS_APPROVAL
        ),
        PlannedSubTask(
            title = "Gather sources & synthesize structured brief",
            role = "Coordinator",
            initialStatus = AgentTaskStatus.PENDING
        )
    )

    /** Safe offline arithmetic evaluator (no eval/shell injection) for agent tool calls. */
    fun evaluateSafeMath(expr: String): Result<Double> = runCatching {
        val tokens = tokenizeMath(expr)
        val parser = MathParser(tokens)
        val result = parser.parseExpression()
        if (parser.hasMore()) error("Unexpected token")
        result
    }

    private fun tokenizeMath(expr: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < expr.length) {
            val ch = expr[i]
            when {
                ch.isWhitespace() -> i++
                ch in "+-*/()" -> {
                    out += ch.toString()
                    i++
                }
                ch.isDigit() || ch == '.' -> {
                    val start = i
                    while (i < expr.length && (expr[i].isDigit() || expr[i] == '.')) i++
                    out += expr.substring(start, i)
                }
                else -> error("Unsupported character: $ch")
            }
        }
        return out
    }

    private class MathParser(private val tokens: List<String>) {
        private var pos = 0
        fun hasMore(): Boolean = pos < tokens.size
        private fun peek(): String? = tokens.getOrNull(pos)

        fun parseExpression(): Double {
            var left = parseTerm()
            while (peek() == "+" || peek() == "-") {
                val op = tokens[pos++]
                val right = parseTerm()
                left = if (op == "+") left + right else left - right
            }
            return left
        }

        private fun parseTerm(): Double {
            var left = parseFactor()
            while (peek() == "*" || peek() == "/") {
                val op = tokens[pos++]
                val right = parseFactor()
                left = if (op == "*") left * right else left / right
            }
            return left
        }

        private fun parseFactor(): Double {
            val tok = peek() ?: error("Unexpected end of expression")
            return when (tok) {
                "(" -> {
                    pos++
                    val v = parseExpression()
                    if (peek() != ")") error("Missing closing parenthesis")
                    pos++
                    v
                }
                "-" -> {
                    pos++
                    -parseFactor()
                }
                else -> {
                    pos++
                    tok.toDouble()
                }
            }
        }
    }

    private val swarmIntentRegex = Regex(
        "\\b(deploy|spawn|launch|spin\\s+up|use|run|start)\\s+(sub[- ]?agents?|agents?|workers?|a\\s+swarm|swarm|parallel\\s+workers?)\\b|\\b/swarm\\b",
        RegexOption.IGNORE_CASE
    )
    private val researchVerbRegex = Regex(
        "\\b(research|investigate|look\\s+up|search|gather|compare|analyze|audit|timeline|history\\s+of|latest\\s+on|find\\s+sources|when\\s+and\\s+where|where\\s+.{1,24}\\s+came\\s+from)\\b",
        RegexOption.IGNORE_CASE
    )
    private val buildVerbRegex = Regex(
        "\\b(build|create|generate|design|make|code|scaffold|animate|visualize|overlay|simulate|plot)\\b.{0,50}\\b(app|page|site|dashboard|canvas|html|ui|screen|component|script|tool|chart|tracker|game|visualizer|widget|animation|map|timeline|preview|file|report)\\b",
        RegexOption.IGNORE_CASE
    )
    private val deepResearchIntentRegex = Regex(
        "\\b(deep\\s+research|extensive\\s+research|thorough(?:ly)?\\s+research|comprehensive\\s+research|research\\s+(?:deeply|extensively|thoroughly)|do\\s+(?:deep|extensive|thorough)\\s+research|investigate\\s+(?:thoroughly|deeply|extensively)|full\\s+dossier|in[- ]depth\\s+(?:research|report|analysis|breakdown)|research\\s+the\\b|research\\s+about\\b)\\b",
        RegexOption.IGNORE_CASE
    )
    private val detailedCanvasIntentRegex = Regex(
        "\\b(detailed|thorough|extensive|comprehensive|high[- ]detail|rich|elaborate|animated\\s+timeline|interactive\\s+map|timeline\\s+map|2d\\s+animated)\\b",
        RegexOption.IGNORE_CASE
    )

    fun isDeepResearchIntent(rawInput: String): Boolean =
        deepResearchIntentRegex.containsMatchIn(rawInput)

    fun isDetailedCanvasIntent(rawInput: String): Boolean =
        detailedCanvasIntentRegex.containsMatchIn(rawInput)

    fun isSwarmIntent(rawInput: String): Boolean {
        val trimmed = rawInput.trim()
        if (trimmed.isBlank()) return false
        if (swarmIntentRegex.containsMatchIn(trimmed)) return true
        if (deepResearchIntentRegex.containsMatchIn(trimmed)) return true
        return com.blueocean.ai.engine.CanvasPreviewEngine.detectCanvasIntent(trimmed).isCanvasRequest
    }

    fun needsResearchWorker(objective: String): Boolean =
        researchVerbRegex.containsMatchIn(objective) ||
            com.blueocean.ai.engine.CanvasPreviewEngine.detectCanvasIntent(objective).needsResearch ||
            com.blueocean.ai.search.WebSearchEngine.isTimeSensitiveQuery(objective) ||
            com.blueocean.ai.search.WebSearchEngine.isPhotoQuery(objective)

    fun needsBuilderWorker(objective: String): Boolean =
        buildVerbRegex.containsMatchIn(objective) ||
            com.blueocean.ai.engine.CanvasPreviewEngine.detectCanvasIntent(objective).isCanvasRequest

    fun cleanResearchSubject(objective: String): String {
        var cleaned = objective.trim()
            .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(?:please\\s+)?(?:deploy\\s+(?:an?\\s+)?(?:agent\\s+)?swarm\\s+to\\s+|use\\s+agents?\\s+to\\s+|swarm\\s+this\\s+and\\s+)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^(?:please\\s+)?(?:do\\s+)?(?:deep|extensive|thorough|comprehensive)?\\s*(?:research|investigate)\\s+(?:as\\s+to|on|about|into|the)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\band\\s+(?:then\\s+)?(?:please\\s+)?(?:build|create|make|generate|design|render|draw|animate|visualize|visualise|code|write)\\s+(?:me\\s+)?(?:a|an|the)?\\s*(?:(?:2d|3d|detailed|thorough|interactive|animated|live|slidable|scrubbable|timeline)\\s+){0,5}(?:animation|canvas|visualization|visualisation|diagram|illustration|web\\s*app|mini[- ]?app|dashboard|chart|graph|map|timeline|simulator|simulation|game|preview)[^.!?]*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\b(?:please\\s+)?(?:build|create|make|generate|design|render|draw|animate|visualize|visualise|code|write)\\s+(?:me\\s+)?(?:a|an|the)?\\s*(?:(?:2d|3d|detailed|thorough|interactive|animated|live|slidable|scrubbable|timeline)\\s+){0,5}(?:animation|canvas|visualization|visualisation|diagram|illustration|web\\s*app|mini[- ]?app|dashboard|chart|graph|map|timeline|simulator|simulation|game|preview)\\s*(?:showing|depicting|illustrating|of)?\\s*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\b(?:and\\s+)?overlay\\s+(?:them|it|this|that)?\\s*(?:onto|on)\\s+(?:a|an|the)?\\s*(?:interactive\\s+)?map\\b[^.!?]*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\bbased\\s+on\\s+public(?:ly\\s+available)?\\s+data\\b", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\btheme\\s+it\\b[^.!?]*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\b(?:and\\s+)?(?:allow|include|with|add)\\s+(?:a|an)?\\s*(?:slidable|interactive|scrubbable)?\\s*(?:time\\s*scale|timeline|slider|playback|controls?)\\b[^.!?]*", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[.!?]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.length < 6) {
            cleaned = objective.replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+"), " ").trim()
        }
        // Truncate only on a word boundary so queries never end mid-word
        val words = cleaned.split(" ").filter { it.isNotBlank() }
        val sb = StringBuilder()
        for (w in words) {
            if (sb.length + w.length + 1 > 110) break
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(w)
        }
        return sb.toString().ifBlank { cleaned.take(110) }
    }

    fun decomposeSwarmWorkers(objective: String): List<SwarmWorkerSpec> {
        val workers = mutableListOf<SwarmWorkerSpec>()
        val includeResearch = needsResearchWorker(objective)
        val includeBuilder = needsBuilderWorker(objective)
        val researchSubject = cleanResearchSubject(objective)

        if (includeResearch) {
            workers += SwarmWorkerSpec(
                id = "worker_research",
                role = SwarmWorkerRole.WEB_RESEARCH,
                title = "Web Research",
                lane = WorkerExecutionLane.IO_PARALLEL,
                queryOrObjective = researchSubject
            )
            workers += SwarmWorkerSpec(
                id = "worker_extractor",
                role = SwarmWorkerRole.FACT_TIMELINE_EXTRACTOR,
                title = "Facts & Timeline",
                lane = WorkerExecutionLane.IO_PARALLEL,
                queryOrObjective = researchSubject
            )
        }

        if (includeBuilder) {
            workers += SwarmWorkerSpec(
                id = "worker_builder",
                role = SwarmWorkerRole.CANVAS_BUILDER,
                title = "Canvas Builder",
                lane = WorkerExecutionLane.LLM_SERIALIZED,
                queryOrObjective = objective
            )
        }

        workers += SwarmWorkerSpec(
            id = "worker_synthesis",
            role = SwarmWorkerRole.SYNTHESIS,
            title = "Synthesis",
            lane = WorkerExecutionLane.LLM_SERIALIZED,
            queryOrObjective = objective
        )

        return workers.take(4)
    }

    fun buildSpokenSwarmLaunchNotice(workers: List<SwarmWorkerSpec>): String {
        val labels = workers.map { it.role.spokenLabel }.distinct()
        val joined = when (labels.size) {
            0 -> "helper workers"
            1 -> "${labels[0]} worker"
            2 -> "${labels[0]} and ${labels[1]} workers"
            else -> labels.dropLast(1).joinToString(", ") + ", and ${labels.last()} workers"
        }
        return "I've spun up $joined on that in the background. You can keep talking to me while they work, and I'll drop the live result right into your chat."
    }

}
