package com.blueocean.ai.engine.overlay

import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.engine.NativeLlamaBridge
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.WebSource
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class OverlayIntent { CHAT, SEARCH, TOOL, MEMORY, CANVAS, SWARM, QUICK_WRITE }
enum class ModelFamily { QWEN3_5, LFM3, LLAMA3, GEMMA, BITNET, UNKNOWN }

data class OverlayRoutePlan(
    val intent: OverlayIntent,
    val recommendedThinking: ThinkingLevel,
    val needsWebSearch: Boolean,
    val needsVaultSearch: Boolean,
    val steps: List<String>,
    val specialistLoraTag: String? = null
)

data class CandidateScore(
    val candidateIndex: Int,
    val text: String,
    val score: Double,
    val defects: List<String>
)

data class LoraAdapterEntry(
    val family: ModelFamily,
    val taskTag: String,
    val filePath: String,
    val scale: Float = 0.85f
)

/**
 * Phase 5: Universal Model-Agnostic Cognitive Overlay.
 *
 * Wraps ANY interchangeable small local GGUF model (Qwen3.5-2B/4B/9B, LFM3-1.7B, Gemma, BitNet)
 * with 5 portable intelligence layers:
 * 1. IntentRouterPlanner (sub-ms deterministic + GBNF-constrained routing & task decomposition)
 * 2. SemanticContextAssembler (Vault + Memory dense/FTS4 retrieval under strict token budget)
 * 3. GbnfGrammarLibrary (token-level schema enforcement)
 * 4. TextCriticVerifier (deterministic + Best-of-N candidate scoring & targeted repair)
 * 5. FamilyLoraManager (optional per-family 15-25 MB micro-LoRA hot-swap with safe fallback)
 */
object CognitiveOverlayEngine {

    fun detectModelFamily(modelId: String): ModelFamily {
        val id = modelId.lowercase(Locale.ROOT)
        return when {
            id.contains("qwen") -> ModelFamily.QWEN3_5
            id.contains("lfm") -> ModelFamily.LFM3
            id.contains("llama") -> ModelFamily.LLAMA3
            id.contains("gemma") -> ModelFamily.GEMMA
            id.contains("bitnet") -> ModelFamily.BITNET
            else -> ModelFamily.UNKNOWN
        }
    }

    /** Layer 1: Fast deterministic intent routing & multi-step decomposition (zero reload cost). */
    fun routeAndPlan(prompt: String, currentThinking: ThinkingLevel, isVoiceCall: Boolean = false): OverlayRoutePlan {
        val lower = prompt.trim().lowercase(Locale.ROOT)
        val isMemory = Regex("\\b(remember that|don['’]t forget|save to memory|forget that|what do you remember)\\b").containsMatchIn(lower)
        val isQuickWrite = Regex("\\b(quick write|reply to this|rewrite this message|draft a reply|insert into)\\b").containsMatchIn(lower)
        val isDeviceTool = Regex("\\b(calendar|schedule a meeting|set an alarm|set a timer|remind me|draft an email|text |sms |missed messages|notifications|my photos|find photo)\\b").containsMatchIn(lower)
        val isCanvas = Regex("\\b(build an? (?:interactive|app|game|calculator|dashboard|chart|visualizer|simulation)|draw an?|animate)\\b").containsMatchIn(lower)
        val isSwarm = lower.startsWith("/swarm") || lower.startsWith("/gauntlet") ||
            Regex("\\b(deep research|comprehensive report|compare .* in detail)\\b").containsMatchIn(lower)
        val needsSearch = isSwarm || Regex("\\b(latest|today|2026|current price|news|weather|stock|who won|release notes)\\b").containsMatchIn(lower)
        val needsVault = Regex("\\b(my files|my notes|my pdf|in my vault|from the document|my docs)\\b").containsMatchIn(lower)

        val intent = when {
            isSwarm -> OverlayIntent.SWARM
            isCanvas -> OverlayIntent.CANVAS
            isQuickWrite -> OverlayIntent.QUICK_WRITE
            isDeviceTool -> OverlayIntent.TOOL
            isMemory -> OverlayIntent.MEMORY
            needsSearch -> OverlayIntent.SEARCH
            else -> OverlayIntent.CHAT
        }

        val recommendedThinking = when {
            isVoiceCall -> ThinkingLevel.OFF
            intent == OverlayIntent.SWARM || intent == OverlayIntent.CANVAS -> maxOf(currentThinking, ThinkingLevel.MED)
            intent == OverlayIntent.TOOL || intent == OverlayIntent.MEMORY -> ThinkingLevel.LOW
            else -> currentThinking
        }

        val steps = when (intent) {
            OverlayIntent.SWARM -> listOf(
                "Gather live sources and local vault passages",
                "Extract verified dated facts and reconcile conflicts",
                "Synthesize structured answer with inline citations"
            )
            OverlayIntent.CANVAS -> listOf(
                "Plan layout, interactive controls, and data bindings",
                "Generate clean self-contained HTML5/BO.* implementation",
                "Validate delimiters and repair any syntax defect"
            )
            OverlayIntent.TOOL -> listOf(
                "Identify exact device tool and required parameters",
                "Execute or request 1-tap user confirmation",
                "Report concise verified outcome"
            )
            else -> emptyList()
        }

        val loraTag = when (intent) {
            OverlayIntent.TOOL, OverlayIntent.MEMORY, OverlayIntent.QUICK_WRITE -> "tools"
            OverlayIntent.CANVAS -> "canvas"
            OverlayIntent.SWARM, OverlayIntent.SEARCH -> "research"
            else -> null
        }

        return OverlayRoutePlan(
            intent = intent,
            recommendedThinking = recommendedThinking,
            needsWebSearch = needsSearch,
            needsVaultSearch = needsVault,
            steps = steps,
            specialistLoraTag = loraTag
        )
    }

    /** Formats Layer 1 decomposition steps as a compact user-turn scaffold (never mutates static system prefix). */
    fun buildPlanScaffold(plan: OverlayRoutePlan): String {
        if (plan.steps.isEmpty()) return ""
        return buildString {
            append("[Execution Plan]\n")
            plan.steps.forEachIndexed { idx, s -> append("${idx + 1}. $s\n") }
        }.trim()
    }

    /** Layer 2: Compact local Vault retrieval block under strict character budget to keep small models focused. */
    fun buildVaultContextBlock(db: BlueOceanDb, query: String, maxChars: Int = 900): String {
        val chunks = runCatching { db.searchVaultChunks(query, limit = 5) }.getOrDefault(emptyList())
        if (chunks.isEmpty()) return ""
        val sb = StringBuilder("[Local Vault Passages]\n")
        for (c in chunks) {
            val entry = "- (${c.docTitle}, p.${c.pageNumber}${if (c.heading.isNotBlank()) " · ${c.heading}" else ""}): ${c.body.trim()}\n"
            if (sb.length + entry.length > maxChars) break
            sb.append(entry)
        }
        return sb.toString().trim()
    }

    /**
     * Layer 4: Model-agnostic deterministic Text Verifier & Best-of-N candidate ranker.
     * Operates purely on output text, so it improves ANY swappable small model equally.
     */
    fun scoreCandidate(
        candidateIndex: Int,
        text: String,
        sources: List<WebSource> = emptyList(),
        expectCodeOrCanvas: Boolean = false
    ): CandidateScore {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return CandidateScore(candidateIndex, trimmed, 0.0, listOf("empty_output"))

        var score = 5.0
        val defects = mutableListOf<String>()

        // 1. Repetition loop check
        val rep = RepetitionGuard.checkStreaming(trimmed)
        if (rep.tripped) {
            score -= 2.2
            defects += "repetition:${rep.reason}"
        }

        // 2. Unclosed <think> or leaked tool markup
        val openThink = Regex("<think>", RegexOption.IGNORE_CASE).findAll(trimmed).count()
        val closeThink = Regex("</think>", RegexOption.IGNORE_CASE).findAll(trimmed).count()
        if (openThink != closeThink) {
            score -= 1.0
            defects += "unclosed_think"
        }

        // 3. Code/Canvas structural verification
        if (expectCodeOrCanvas) {
            val defect = CanvasPreviewEngine.detectCodeDefects(trimmed)
            if (defect != null) {
                score -= 2.0
                defects += "code_defect:$defect"
            }
        }

        // 4. Citation grounding check when sources were provided
        if (sources.isNotEmpty()) {
            val ver = CitationVerifier.verify(trimmed, sources)
            if (ver.strippedPhantomCount > 0) {
                score -= (ver.strippedPhantomCount * 0.4).coerceAtMost(1.5)
                defects += "hallucinated_citations:${ver.strippedPhantomCount}"
            }
        }

        // 5. Minimum substance check
        if (trimmed.length < 16) {
            score -= 1.0
            defects += "too_short"
        }

        return CandidateScore(candidateIndex, trimmed, score.coerceIn(0.0, 5.0), defects)
    }

    /** Selects the highest-scoring candidate from a Best-of-N generation pass. */
    fun selectBestCandidate(
        candidates: List<String>,
        sources: List<WebSource> = emptyList(),
        expectCodeOrCanvas: Boolean = false
    ): CandidateScore {
        if (candidates.isEmpty()) return CandidateScore(0, "", 0.0, listOf("no_candidates"))
        return candidates
            .mapIndexed { idx, c -> scoreCandidate(idx, c, sources, expectCodeOrCanvas) }
            .maxByOrNull { it.score }!!
    }

    /** Determines whether Best-of-N verification is safe for current thinking tier & thermal budget. */
    fun shouldRunBestOfN(thinkingLevel: ThinkingLevel, isVoiceCall: Boolean, thermalBand: ThermalBand): Boolean {
        if (isVoiceCall) return false
        if (thermalBand.ordinal >= ThermalBand.HARD_THROTTLE.ordinal) return false
        return thinkingLevel == ThinkingLevel.HIGH || thinkingLevel == ThinkingLevel.XHIGH
    }

    /**
     * Layer 5: Per-family Micro-LoRA adapter manager.
     * Auto-matches adapter architecture family to active base model; silently no-ops if incompatible
     * or if the prebuilt native binary lacks CAP_LORA_ADAPTERS.
     */
    suspend fun activateSpecialistLoraIfAvailable(
        loraDir: File,
        activeModelId: String,
        taskTag: String?,
        bridge: NativeLlamaBridge = BlueOceanCoreRuntime.llamaBridge
    ): Boolean {
        if (taskTag.isNullOrBlank() || !bridge.hasCapability(NativeLlamaBridge.CAP_LORA_ADAPTERS)) {
            return false
        }
        val family = detectModelFamily(activeModelId)
        if (family == ModelFamily.UNKNOWN) return false
        val manifestFile = File(loraDir, "manifest.json")
        if (!manifestFile.exists()) return false

        val matched = runCatching {
            val root = JSONObject(manifestFile.readText())
            val arr = root.optJSONArray("adapters") ?: return false
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val famStr = o.optString("family").uppercase(Locale.ROOT)
                val tag = o.optString("task_tag").lowercase(Locale.ROOT)
                val relPath = o.optString("file").trim()
                val scale = o.optDouble("scale", 0.85).toFloat()
                if (famStr == family.name && tag == taskTag.lowercase(Locale.ROOT) && relPath.isNotBlank()) {
                    val f = File(loraDir, relPath)
                    if (f.exists() && f.length() > 1024L) {
                        return@runCatching LoraAdapterEntry(family, tag, f.absolutePath, scale)
                    }
                }
            }
            null
        }.getOrNull() ?: return false

        val handle = bridge.loadLoraAdapter(matched.filePath)
        if (handle == 0L) return false
        return bridge.setLoraAdapter(handle, matched.scale)
    }
}
