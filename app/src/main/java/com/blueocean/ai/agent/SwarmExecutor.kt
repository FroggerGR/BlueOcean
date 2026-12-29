package com.blueocean.ai.agent

import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

data class SwarmModelProfile(
    val builderMaxTokens: Int,
    val repairMaxTokens: Int,
    val synthesisMaxTokens: Int,
    val builderTemperature: Float,
    val repairTemperature: Float,
    val synthesisTemperature: Float,
    val topP: Float,
    val topK: Int
) {
    companion object {
        fun forModelId(modelId: String): SwarmModelProfile {
            val id = modelId.lowercase()
            return when {
                id.contains("lfm") -> SwarmModelProfile(
                    builderMaxTokens = 2048,
                    repairMaxTokens = 1536,
                    synthesisMaxTokens = 512,
                    builderTemperature = 0.22f,
                    repairTemperature = 0.18f,
                    synthesisTemperature = 0.50f,
                    topP = 0.82f,
                    topK = 20
                )
                id.contains("0.8b") -> SwarmModelProfile(
                    builderMaxTokens = 1400,
                    repairMaxTokens = 1024,
                    synthesisMaxTokens = 384,
                    builderTemperature = 0.25f,
                    repairTemperature = 0.18f,
                    synthesisTemperature = 0.55f,
                    topP = 0.84f,
                    topK = 24
                )
                else -> SwarmModelProfile(
                    builderMaxTokens = 2048,
                    repairMaxTokens = 1536,
                    synthesisMaxTokens = 560,
                    builderTemperature = 0.28f,
                    repairTemperature = 0.20f,
                    synthesisTemperature = 0.60f,
                    topP = 0.86f,
                    topK = 28
                )
            }
        }
    }
}

/**
 * Executes a decomposed SwarmWorkerSpec list:
 * - Phase 1 (IO_PARALLEL): Web Research + Fact/Timeline Extraction run concurrently via async/awaitAll.
 * - Phase 2 (LLM_SERIALIZED): Canvas Builder (with 1-pass LLM self-repair on detected code defects)
 *   and Synthesis run strictly sequentially through the injected serialized LLM runner.
 */
class SwarmExecutor(
    private val searchFn: suspend (query: String) -> Pair<List<WebSource>, List<WebPhoto>>,
    private val generateFn: suspend (
        worker: SwarmWorkerSpec,
        sourcesBlock: String,
        extractedFactsBlock: String,
        priorBuildOutput: String
    ) -> Pair<String, Double>,
    private val repairFn: (suspend (
        worker: SwarmWorkerSpec,
        brokenDraft: String,
        defect: String,
        sourcesBlock: String,
        extractedFactsBlock: String
    ) -> Pair<String, Double>)? = null
) {
    suspend fun execute(
        workers: List<SwarmWorkerSpec>,
        onTelemetry: (List<SwarmWorkerState>) -> Unit,
        onWorkerDone: (SwarmWorkerState) -> Unit = {}
    ): SwarmExecutionResult {
        val stateMap = linkedMapOf<String, SwarmWorkerState>()
        workers.forEach { spec ->
            stateMap[spec.id] = SwarmWorkerState(
                id = spec.id,
                role = spec.role,
                title = spec.title,
                status = AgentTaskStatus.PENDING,
                progress = 0f,
                summary = "Queued",
                lane = spec.lane
            )
        }
        fun emit() = onTelemetry(stateMap.values.toList())
        fun updateWorker(
            id: String,
            status: AgentTaskStatus,
            progress: Float,
            summary: String,
            notifyDone: Boolean = false
        ) {
            val prev = stateMap[id] ?: return
            val next = prev.copy(status = status, progress = progress.coerceIn(0f, 1f), summary = summary)
            stateMap[id] = next
            emit()
            if (notifyDone) onWorkerDone(next)
        }

        emit()

        // Phase 1: Parallel IO workers
        val researchWorker = workers.firstOrNull { it.role == SwarmWorkerRole.WEB_RESEARCH }
        val extractorWorker = workers.firstOrNull { it.role == SwarmWorkerRole.FACT_TIMELINE_EXTRACTOR }

        var allSources: List<WebSource> = emptyList()
        var allPhotos: List<WebPhoto> = emptyList()
        var extractedFactsBlock = ""
        var searchFailed = false

        if (researchWorker != null) {
            updateWorker(researchWorker.id, AgentTaskStatus.RUNNING, 0.25f, "Searching live web…")
            if (extractorWorker != null) {
                updateWorker(extractorWorker.id, AgentTaskStatus.RUNNING, 0.15f, "Waiting on sources…")
            }

            val subQueries = buildSubQueries(researchWorker.queryOrObjective)
            val pairResults = coroutineScope {
                subQueries.map { sq ->
                    async(Dispatchers.IO) {
                        runCatching { searchFn(sq) }.getOrNull()
                    }
                }.awaitAll()
            }

            val mergedSources = mutableListOf<WebSource>()
            val seenUrls = HashSet<String>()
            val mergedPhotos = mutableListOf<WebPhoto>()
            for (res in pairResults.filterNotNull()) {
                for (src in res.first) {
                    val key = src.url.lowercase().substringBefore("#").trimEnd('/')
                    if (seenUrls.add(key)) mergedSources += src
                }
                mergedPhotos += res.second
            }
            allSources = mergedSources.take(8).mapIndexed { idx, s -> s.copy(index = idx + 1) }
            allPhotos = mergedPhotos.distinctBy { it.imageUrl }.take(3)
            searchFailed = allSources.isEmpty()

            updateWorker(
                researchWorker.id,
                AgentTaskStatus.VERIFIED,
                1.0f,
                if (searchFailed) "No live sources found" else "${allSources.size} sources found",
                notifyDone = true
            )

            if (extractorWorker != null) {
                extractedFactsBlock = extractFactsAndTimeline(allSources, maxFacts = 8)
                val factCount = extractedFactsBlock.lines().count { it.startsWith("- ") }
                updateWorker(
                    extractorWorker.id,
                    AgentTaskStatus.VERIFIED,
                    1.0f,
                    if (factCount > 0) "$factCount key facts extracted" else "No dated facts found",
                    notifyDone = true
                )
            }
        }

        val sourcesBlock = allSources.joinToString("\n\n") { s ->
            "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(750)}"
        }

        // Phase 2: Serialized local LLM workers
        val builderWorker = workers.firstOrNull { it.role == SwarmWorkerRole.CANVAS_BUILDER }
        var buildOutput = ""
        var lastTps = 0.0

        if (builderWorker != null) {
            updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.35f, "Coding interactive canvas from scratch…")
            val (built, tps) = generateFn(builderWorker, sourcesBlock, extractedFactsBlock, "")
            buildOutput = built
            if (tps > 0.1) lastTps = tps

            val initialDefect = CanvasPreviewEngine.detectCodeDefects(buildOutput)
            var finalDefect = initialDefect
            if (initialDefect != null && repairFn != null) {
                updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.72f, "Self-repairing code defect…")
                val (repaired, repairTps) = repairFn.invoke(
                    builderWorker,
                    buildOutput,
                    initialDefect,
                    sourcesBlock,
                    extractedFactsBlock
                )
                if (repairTps > 0.1) lastTps = repairTps
                if (repaired.isNotBlank()) {
                    val repairedDefect = CanvasPreviewEngine.detectCodeDefects(repaired)
                    if (repairedDefect == null || buildOutput.isBlank()) {
                        buildOutput = repaired
                        finalDefect = repairedDefect
                    }
                }
            }

            updateWorker(
                builderWorker.id,
                AgentTaskStatus.VERIFIED,
                1.0f,
                when {
                    finalDefect == null && initialDefect != null -> "Repaired & verified"
                    finalDefect == null -> "Interactive canvas ready"
                    else -> "Code draft ready (check diagnostics)"
                },
                notifyDone = true
            )
        }

        val synthesisWorker = workers.firstOrNull { it.role == SwarmWorkerRole.SYNTHESIS }
        val finalAnswer = if (synthesisWorker != null) {
            updateWorker(synthesisWorker.id, AgentTaskStatus.RUNNING, 0.45f, "Synthesizing response…")
            val (synth, tps) = generateFn(synthesisWorker, sourcesBlock, extractedFactsBlock, buildOutput)
            if (tps > 0.1) lastTps = tps
            updateWorker(
                synthesisWorker.id,
                AgentTaskStatus.VERIFIED,
                1.0f,
                "Complete",
                notifyDone = true
            )
            synth.ifBlank { buildOutput }
        } else {
            buildOutput
        }

        return SwarmExecutionResult(
            workers = stateMap.values.toList(),
            sources = allSources,
            photos = allPhotos,
            heroPhoto = allPhotos.firstOrNull(),
            extractedFactsBlock = extractedFactsBlock,
            finalAnswer = finalAnswer,
            builderOutput = buildOutput,
            artifacts = emptyList(),
            canvasPayload = null,
            searchFailed = searchFailed,
            tokensPerSec = lastTps
        )
    }

    private fun buildSubQueries(objective: String): List<String> {
        val subject = NeonAgentOrchestrator.cleanResearchSubject(objective).ifBlank {
            objective
                .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }.take(95)
        if (subject.isBlank()) return emptyList()
        val keywords = com.blueocean.ai.search.WebSearchEngine.extractSearchKeywords(subject).ifBlank { subject }
        val secondarySuffix = when {
            Regex("\\b(flight|plane|bomber|strike|route|map|ship|launch|attack|mission)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(subject) -> "timeline origin location details"
            Regex("\\b(price|market|stock|rate|gdp|population|stats|data|chart)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(subject) -> "latest figures statistics breakdown"
            else -> "key facts timeline details"
        }
        return listOf(keywords, "$keywords $secondarySuffix").distinct()
    }

    companion object {
        private val dateOrYearRegex = Regex(
            "\\b((?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+\\d{1,2},?\\s+(?:18|19|20)\\d{2}|(?:18|19|20)\\d{2}-\\d{2}-\\d{2}|(?:18|19|20)\\d{2}|\\d{1,2}:\\d{2}\\s*(?:AM|PM|UTC|GMT|EST|CST|EDT|CDT)?)\\b",
            RegexOption.IGNORE_CASE
        )
        private val metricRegex = Regex(
            "\\b\\d+(?:[.,]\\d+)?\\s*(?:%|km|mi|miles|knots|ft|feet|meters|m|hours?|hrs?|minutes?|min|million|billion|thousand|aircraft|planes|bases?)\\b",
            RegexOption.IGNORE_CASE
        )
        private val properEntityRegex = Regex("\\b[A-Z][a-z]{2,}(?:\\s+[A-Z][a-zA-Z]{2,})+\\b")

        /**
         * Source-diverse high-signal fact extractor: prioritizes sentences containing dates/times,
         * quantitative metrics, and named locations/entities across multiple sources (round-robin).
         */
        fun extractFactsAndTimeline(sources: List<WebSource>, maxFacts: Int = 8): String {
            if (sources.isEmpty()) return ""

            data class ScoredFact(val sourceIndex: Int, val score: Int, val text: String)

            val perSource = sources.map { src ->
                val text = src.fullText.ifBlank { src.snippet }
                val sentences = text.split(Regex("(?<=[.!?])\\s+"))
                val scored = sentences.mapNotNull { raw ->
                    val clean = raw.replace(Regex("\\s+"), " ").trim()
                    if (clean.length !in 25..260) return@mapNotNull null
                    var score = 0
                    if (dateOrYearRegex.containsMatchIn(clean)) score += 3
                    if (metricRegex.containsMatchIn(clean)) score += 2
                    if (properEntityRegex.containsMatchIn(clean)) score += 1
                    if (score > 0) ScoredFact(src.index, score, clean) else null
                }.sortedByDescending { it.score }
                scored.toMutableList()
            }

            val bullets = linkedSetOf<String>()
            var madeProgress = true
            while (bullets.size < maxFacts && madeProgress) {
                madeProgress = false
                for (bucket in perSource) {
                    if (bullets.size >= maxFacts) break
                    if (bucket.isNotEmpty()) {
                        val next = bucket.removeAt(0)
                        bullets += "- [${next.sourceIndex}] ${next.text}"
                        madeProgress = true
                    }
                }
            }

            if (bullets.isEmpty()) {
                sources.take(maxFacts).forEach { src ->
                    val snip = src.snippet.ifBlank { src.title }.trim().take(200)
                    if (snip.isNotBlank()) bullets += "- [${src.index}] $snip"
                }
            }
            return bullets.joinToString("\n")
        }
    }
}
