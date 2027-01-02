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
        fun forModelId(
            modelId: String,
            isDetailedCanvas: Boolean = false,
            isDeepResearch: Boolean = false
        ): SwarmModelProfile {
            val id = modelId.lowercase()
            val base = when {
                id.contains("lfm") -> SwarmModelProfile(
                    builderMaxTokens = 2400,
                    repairMaxTokens = 1800,
                    synthesisMaxTokens = 768,
                    builderTemperature = 0.22f,
                    repairTemperature = 0.18f,
                    synthesisTemperature = 0.50f,
                    topP = 0.85f,
                    topK = 24
                )
                id.contains("9b") -> SwarmModelProfile(
                    builderMaxTokens = 3072,
                    repairMaxTokens = 2048,
                    synthesisMaxTokens = 1280,
                    builderTemperature = 0.30f,
                    repairTemperature = 0.20f,
                    synthesisTemperature = 0.65f,
                    topP = 0.90f,
                    topK = 32
                )
                id.contains("4b") -> SwarmModelProfile(
                    builderMaxTokens = 2800,
                    repairMaxTokens = 2048,
                    synthesisMaxTokens = 1024,
                    builderTemperature = 0.28f,
                    repairTemperature = 0.20f,
                    synthesisTemperature = 0.62f,
                    topP = 0.88f,
                    topK = 28
                )
                else -> SwarmModelProfile(
                    builderMaxTokens = 2400,
                    repairMaxTokens = 1800,
                    synthesisMaxTokens = 896,
                    builderTemperature = 0.28f,
                    repairTemperature = 0.20f,
                    synthesisTemperature = 0.60f,
                    topP = 0.86f,
                    topK = 24
                )
            }
            return base.copy(
                builderMaxTokens = if (isDetailedCanvas) maxOf(base.builderMaxTokens, 3600) else base.builderMaxTokens,
                repairMaxTokens = if (isDetailedCanvas) maxOf(base.repairMaxTokens, 2400) else base.repairMaxTokens,
                synthesisMaxTokens = if (isDeepResearch) maxOf(base.synthesisMaxTokens, 1600) else base.synthesisMaxTokens
            )
        }
    }
}

/**
 * Executes a decomposed SwarmWorkerSpec list:
 * - Phase 1 (IO_PARALLEL): Wave-1 Web Research (2-6 sub-queries depending on Deep Research / Think Level),
 *   optional Wave-2 Gap-Filling verification queries, and source-diverse Fact/Timeline Extraction.
 * - Phase 2 (LLM_SERIALIZED): Optional 2-stage Canvas Architecture Blueprint -> Full Canvas Build
 *   (with 1-pass LLM self-repair on detected defects) -> Final Cited Synthesis.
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
    ) -> Pair<String, Double>)? = null,
    private val isDeepResearch: Boolean = false,
    private val isDetailedCanvas: Boolean = false,
    private val desiredSubQueryCount: Int = if (isDeepResearch) 5 else 2,
    private val gapQueryFn: (suspend (objective: String, currentFacts: String) -> List<String>)? = null,
    private val architectureFn: (suspend (worker: SwarmWorkerSpec, extractedFactsBlock: String) -> String)? = null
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

        // Phase 1: Parallel IO workers (Wave 1 + optional Wave 2 Deep Research Gap-Filling)
        val researchWorker = workers.firstOrNull { it.role == SwarmWorkerRole.WEB_RESEARCH }
        val extractorWorker = workers.firstOrNull { it.role == SwarmWorkerRole.FACT_TIMELINE_EXTRACTOR }

        var allSources: List<WebSource> = emptyList()
        var allPhotos: List<WebPhoto> = emptyList()
        var extractedFactsBlock = ""
        var searchFailed = false

        if (researchWorker != null) {
            val targetSubQueries = desiredSubQueryCount.coerceIn(2, 6)
            val maxTotalSources = if (isDeepResearch) 14 else 8
            val maxFacts = if (isDeepResearch) 14 else 8

            updateWorker(
                researchWorker.id,
                AgentTaskStatus.RUNNING,
                0.20f,
                if (isDeepResearch) "Deep Research Wave 1 ($targetSubQueries queries)…" else "Searching live web…"
            )
            if (extractorWorker != null) {
                updateWorker(extractorWorker.id, AgentTaskStatus.RUNNING, 0.15f, "Waiting on sources…")
            }

            val subQueries = buildSubQueries(researchWorker.queryOrObjective, maxQueries = targetSubQueries)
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
            fun mergeBatch(batch: List<Pair<List<WebSource>, List<WebPhoto>>?>) {
                for (res in batch.filterNotNull()) {
                    for (src in res.first) {
                        val key = src.url.lowercase().substringBefore("#").trimEnd('/')
                        if (seenUrls.add(key)) mergedSources += src
                    }
                    mergedPhotos += res.second
                }
            }
            mergeBatch(pairResults)

            // Wave 2: Automatic Gap-Filling for Deep Research
            if (isDeepResearch && gapQueryFn != null) {
                updateWorker(
                    researchWorker.id,
                    AgentTaskStatus.RUNNING,
                    0.65f,
                    "Wave 1: ${mergedSources.size} sources · Checking gaps…"
                )
                val wave1Facts = extractFactsAndTimeline(
                    mergedSources.take(8).mapIndexed { i, s -> s.copy(index = i + 1) },
                    maxFacts = 8
                )
                val followUpQueries = runCatching { gapQueryFn?.invoke(researchWorker.queryOrObjective, wave1Facts).orEmpty() }
                    .getOrDefault(emptyList())
                    .filter { it.length >= 3 }
                    .distinctBy { it.lowercase() }
                    .take(3)
                if (followUpQueries.isNotEmpty()) {
                    updateWorker(
                        researchWorker.id,
                        AgentTaskStatus.RUNNING,
                        0.82f,
                        "Deep Research Wave 2 (${followUpQueries.size} gap queries)…"
                    )
                    val wave2Results = coroutineScope {
                        followUpQueries.map { fq ->
                            async(Dispatchers.IO) {
                                runCatching { searchFn(fq) }.getOrNull()
                            }
                        }.awaitAll()
                    }
                    mergeBatch(wave2Results)
                }
            }

            allSources = mergedSources.take(maxTotalSources).mapIndexed { idx, s -> s.copy(index = idx + 1) }
            allPhotos = mergedPhotos.distinctBy { it.imageUrl }.take(4)
            searchFailed = allSources.isEmpty()

            updateWorker(
                researchWorker.id,
                if (searchFailed) AgentTaskStatus.FAILED else AgentTaskStatus.VERIFIED,
                1.0f,
                if (searchFailed) "No live sources found" else "${allSources.size} sources gathered",
                notifyDone = true
            )

            if (extractorWorker != null) {
                extractedFactsBlock = extractFactsAndTimeline(allSources, maxFacts = maxFacts)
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

        val perSourceChars = if (isDeepResearch) 540 else 750
        val sourcesBlock = allSources.joinToString("\n\n") { s ->
            "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(perSourceChars)}"
        }

        // Phase 2: Serialized local LLM workers
        val builderWorker = workers.firstOrNull { it.role == SwarmWorkerRole.CANVAS_BUILDER }
        var buildOutput = ""
        var lastTps = 0.0

        if (builderWorker != null) {
            var enrichedFacts = extractedFactsBlock
            // Stage 1 (Detailed Canvas): Architecture Blueprint before full code build
            if (isDetailedCanvas && architectureFn != null) {
                updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.22f, "Designing visual architecture spec…")
                val blueprint = runCatching { architectureFn?.invoke(builderWorker, extractedFactsBlock).orEmpty() }.getOrDefault("")
                if (blueprint.isNotBlank()) {
                    enrichedFacts = buildString {
                        if (extractedFactsBlock.isNotBlank()) {
                            append(extractedFactsBlock).append("\n\n")
                        }
                        append("Visual Architecture Blueprint (follow layers & coordinates strictly):\n")
                        append(blueprint.take(1400))
                    }
                }
            }

            updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.45f, "Coding interactive canvas from scratch…")
            val (built, tps) = generateFn(builderWorker, sourcesBlock, enrichedFacts, "")
            buildOutput = built
            if (tps > 0.1) lastTps = tps

            val initialDefect = CanvasPreviewEngine.detectCodeDefects(buildOutput)
            var finalDefect = initialDefect
            if (initialDefect != null && repairFn != null) {
                updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.78f, "Self-repairing code defect…")
                val (repaired, repairTps) = repairFn.invoke(
                    builderWorker,
                    buildOutput,
                    initialDefect,
                    sourcesBlock,
                    enrichedFacts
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
                if (finalDefect == null) AgentTaskStatus.VERIFIED else AgentTaskStatus.DEGRADED,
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
            updateWorker(
                synthesisWorker.id,
                AgentTaskStatus.RUNNING,
                0.45f,
                if (isDeepResearch) "Synthesizing cited research dossier…" else "Synthesizing response…"
            )
            val (rawSynth, tps) = generateFn(synthesisWorker, sourcesBlock, extractedFactsBlock, buildOutput)
            if (tps > 0.1) lastTps = tps
            val cleanSynth = com.blueocean.ai.engine.ResponseCleaner.cleanForFinal(rawSynth, thinkingPreOpened = false)
                .ifBlank { com.blueocean.ai.engine.ResponseCleaner.cleanForFinal(buildOutput, thinkingPreOpened = false) }
            val hasValidOutput = cleanSynth.isNotBlank()
            updateWorker(
                synthesisWorker.id,
                if (hasValidOutput) AgentTaskStatus.VERIFIED else AgentTaskStatus.DEGRADED,
                1.0f,
                if (hasValidOutput) "Complete" else "No synthesized answer",
                notifyDone = true
            )
            cleanSynth
        } else {
            com.blueocean.ai.engine.ResponseCleaner.cleanForFinal(buildOutput, thinkingPreOpened = false)
                .ifBlank { buildOutput }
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

    private fun buildSubQueries(objective: String, maxQueries: Int = 2): List<String> {
        val subject = NeonAgentOrchestrator.cleanResearchSubject(objective).ifBlank {
            objective
                .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
        if (subject.isBlank()) return emptyList()
        val keywords = com.blueocean.ai.search.WebSearchEngine.extractSearchKeywords(subject).ifBlank { subject }
        val isEventOrMilitary = Regex("\\b(flight|plane|bomber|strike|striked|struck|bombing|route|map|ship|launch|attack|mission|iran|war)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(subject)
        val isQuantOrMarket = Regex("\\b(price|market|stock|rate|gdp|population|stats|data|chart|benchmark)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(subject)

        val candidates = mutableListOf<String>()
        candidates += keywords
        when {
            isEventOrMilitary -> {
                candidates += "$keywords timeline dates locations"
                candidates += "$keywords official report details targets"
                candidates += "$keywords origin route aircraft mission"
                candidates += "$keywords aftermath analysis reaction"
                candidates += "$keywords primary sources news"
            }
            isQuantOrMarket -> {
                candidates += "$keywords latest figures statistics breakdown"
                candidates += "$keywords primary data official report"
                candidates += "$keywords comparison trends 2025 2026"
                candidates += "$keywords analysis limitations caveats"
            }
            else -> {
                candidates += "$keywords key facts timeline details"
                candidates += "$keywords primary sources official report"
                candidates += "$keywords in-depth analysis technical breakdown"
                candidates += "$keywords counterarguments caveats limitations"
                candidates += "$keywords latest updates 2025 2026"
            }
        }
        return candidates.distinct().take(maxQueries.coerceIn(1, 6))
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
