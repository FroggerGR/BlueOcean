package com.blueocean.ai.agent

import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Executes a decomposed SwarmWorkerSpec list:
 * - Phase 1 (IO_PARALLEL): Web Research + Fact/Timeline Extraction run truly concurrently via async/awaitAll.
 * - Phase 2 (LLM_SERIALIZED): Canvas Builder (if requested) and Synthesis run strictly sequentially
 *   through the injected serialized LLM runner (backed by BlueOceanCoreRuntime.withSerializedLlmTurn).
 */
class SwarmExecutor(
    private val searchFn: suspend (query: String) -> Pair<List<WebSource>, List<WebPhoto>>,
    private val generateFn: suspend (
        worker: SwarmWorkerSpec,
        sourcesBlock: String,
        extractedFactsBlock: String,
        priorBuildOutput: String
    ) -> Pair<String, Double>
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
                if (searchFailed) "Offline fallback (0 sources)" else "\${allSources.size} sources found",
                notifyDone = true
            )

            if (extractorWorker != null) {
                extractedFactsBlock = extractFactsAndTimeline(allSources)
                val factCount = extractedFactsBlock.lines().count { it.startsWith("- ") }
                updateWorker(
                    extractorWorker.id,
                    AgentTaskStatus.VERIFIED,
                    1.0f,
                    if (factCount > 0) "\$factCount key facts extracted" else "No dated facts found",
                    notifyDone = true
                )
            }
        }

        val sourcesBlock = allSources.joinToString("\n\n") { s ->
            "[\${s.index}] \${s.title} (\${s.domain})\n\${s.fullText.ifBlank { s.snippet }.take(700)}"
        }

        // Phase 2: Serialized local LLM workers
        val builderWorker = workers.firstOrNull { it.role == SwarmWorkerRole.CANVAS_BUILDER }
        var buildOutput = ""
        var lastTps = 0.0

        if (builderWorker != null) {
            updateWorker(builderWorker.id, AgentTaskStatus.RUNNING, 0.35f, "Building interactive canvas…")
            val (built, tps) = generateFn(builderWorker, sourcesBlock, extractedFactsBlock, "")
            buildOutput = built
            if (tps > 0.1) lastTps = tps
            updateWorker(
                builderWorker.id,
                AgentTaskStatus.VERIFIED,
                1.0f,
                if (built.isNotBlank()) "Preview built" else "Fallback synthesizer ready",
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
        val base = objective
            .replace(Regex("^/swarm\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(90)
        if (base.isBlank()) return emptyList()
        val keywords = com.blueocean.ai.search.WebSearchEngine.extractSearchKeywords(base).ifBlank { base }
        return listOf(keywords, "\$keywords timeline locations origin").distinct()
    }

    companion object {
        private val dateOrYearRegex = Regex(
            "\\b((?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]*\\.?\\s+\\d{1,2},?\\s+20\\d{2}|20\\d{2}-\\d{2}-\\d{2}|\\b(19|20)\\d{2}\\b|\\d{1,2}:\\d{2}\\s*(?:AM|PM|UTC|EST|CST|EDT|CDT)?)\\b",
            RegexOption.IGNORE_CASE
        )

        fun extractFactsAndTimeline(sources: List<WebSource>, maxFacts: Int = 6): String {
            if (sources.isEmpty()) return ""
            val bullets = linkedSetOf<String>()
            for (src in sources) {
                val text = src.fullText.ifBlank { src.snippet }
                val sentences = text.split(Regex("(?<=[.!?])\\s+"))
                for (s in sentences) {
                    val clean = s.trim()
                    if (clean.length in 25..240 && dateOrYearRegex.containsMatchIn(clean)) {
                        bullets += "- [\${src.index}] \$clean"
                        if (bullets.size >= maxFacts) break
                    }
                }
                if (bullets.size >= maxFacts) break
            }
            if (bullets.isEmpty()) {
                sources.take(maxFacts).forEach { src ->
                    val snip = src.snippet.ifBlank { src.title }.trim().take(200)
                    if (snip.isNotBlank()) bullets += "- [\${src.index}] \$snip"
                }
            }
            return bullets.joinToString("\n")
        }
    }
}
