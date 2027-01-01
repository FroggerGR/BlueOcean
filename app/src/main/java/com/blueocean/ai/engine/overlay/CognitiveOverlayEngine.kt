package com.blueocean.ai.engine.overlay

import android.content.Context
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.engine.InlineWidgetEngine
import com.blueocean.ai.engine.NativeLlamaBridge
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.WebSource
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

enum class OverlayIntent { CHAT, SEARCH, TOOL, MEMORY, CANVAS, SWARM, QUICK_WRITE, VISION, VAULT }
enum class ModelFamily { QWEN3_5, LFM3, LLAMA3, GEMMA, BITNET, UNKNOWN }

data class OverlayRoutePlan(
    val intent: OverlayIntent,
    val recommendedThinking: ThinkingLevel,
    val needsWebSearch: Boolean,
    val needsVaultSearch: Boolean,
    val steps: List<String>,
    val specialistLoraTag: String? = null,
    val neuralConfidence: Float = 0f
)

data class CandidateScore(
    val candidateIndex: Int,
    val text: String,
    val score: Double,
    val defects: List<String>,
    val neuralProbability: Double? = null
)

data class LoraAdapterEntry(
    val family: ModelFamily,
    val taskTag: String,
    val filePath: String,
    val scale: Float = 0.85f
)

private class Int8RouterModel(
    val intents: List<String>,
    val vocabIndex: Map<String, Int>,
    val scale: Float,
    val weightsInt8: Array<ByteArray>,
    val bias: FloatArray
) {
    fun predict(prompt: String): Pair<String, Float> {
        val rawTokens = Regex("[a-z0-9_/]+").findAll(prompt.lowercase(Locale.ROOT)).map { it.value }.toList()
        val counts = HashMap<Int, Float>()
        for (i in rawTokens.indices) {
            vocabIndex[rawTokens[i]]?.let { idx -> counts[idx] = (counts[idx] ?: 0f) + 1f }
            if (i + 1 < rawTokens.size) {
                vocabIndex["${rawTokens[i]}_${rawTokens[i + 1]}"]?.let { idx ->
                    counts[idx] = (counts[idx] ?: 0f) + 1f
                }
            }
        }
        if (counts.isEmpty()) return "CHAT" to 0f
        var normSq = 0f
        for (v in counts.values) normSq += v * v
        val invNorm = if (normSq > 0f) 1f / sqrt(normSq) else 1f

        val logits = FloatArray(intents.size)
        var maxLogit = Float.NEGATIVE_INFINITY
        for (c in intents.indices) {
            var acc = bias[c]
            val row = weightsInt8[c]
            for ((idx, tf) in counts) {
                acc += (row[idx].toInt() * scale) * (tf * invNorm)
            }
            logits[c] = acc
            if (acc > maxLogit) maxLogit = acc
        }
        var sumExp = 0.0
        val probs = DoubleArray(intents.size)
        for (c in intents.indices) {
            val e = exp((logits[c] - maxLogit).toDouble())
            probs[c] = e
            sumExp += e
        }
        var bestIdx = 0
        var bestProb = 0.0
        for (c in intents.indices) {
            val p = if (sumExp > 0.0) probs[c] / sumExp else 0.0
            if (p > bestProb) {
                bestProb = p
                bestIdx = c
            }
        }
        return intents[bestIdx] to bestProb.toFloat()
    }
}

private class Int8VerifierMlp(
    val inputDim: Int,
    val hiddenDim: Int,
    val scale1: Float,
    val w1: Array<ByteArray>,
    val b1: FloatArray,
    val scale2: Float,
    val w2: ByteArray,
    val b2: Float
) {
    fun scoreProbability(features: FloatArray): Double {
        if (features.size < inputDim) return 0.5
        var z2 = b2.toDouble()
        for (h in 0 until hiddenDim) {
            var z1 = b1[h]
            val row = w1[h]
            for (i in 0 until inputDim) {
                z1 += (row[i].toInt() * scale1) * features[i]
            }
            val act = max(0f, z1)
            z2 += (w2[h].toInt() * scale2).toDouble() * act.toDouble()
        }
        val clamped = z2.coerceIn(-20.0, 20.0)
        return 1.0 / (1.0 + exp(-clamped))
    }
}

/**
 * Phase 5: Universal Model-Agnostic Cognitive Overlay.
 *
 * Wraps ANY interchangeable small local GGUF model (Qwen3.5-2B/4B/9B, LFM3-1.7B, Gemma, BitNet)
 * with 5 portable intelligence layers:
 * 1. IntentRouterPlanner (trained 23 KB INT8 8-intent router + deterministic rules & task decomposition)
 * 2. SemanticContextAssembler (Vault + Memory dense/FTS4 retrieval under strict token budget)
 * 3. GbnfGrammarLibrary (token-level schema enforcement)
 * 4. NeuralTextCriticVerifier (trained 1.6 KB INT8 2-layer MLP verifier + deterministic defect checks)
 * 5. FamilyLoraManager (optional per-family 15-25 MB micro-LoRA hot-swap with safe fallback)
 */
object CognitiveOverlayEngine {

    @Volatile private var routerModel: Int8RouterModel? = null
    @Volatile private var verifierModel: Int8VerifierMlp? = null

    val isNeuralRouterLoaded: Boolean get() = routerModel != null
    val isNeuralVerifierLoaded: Boolean get() = verifierModel != null

    /** Loads both micro-trained INT8 models from Android assets (safe no-op if already loaded). */
    fun loadMicroModelsFromAssets(context: Context): Pair<Boolean, Boolean> {
        val rOk = routerModel != null || runCatching {
            val json = context.assets.open("router_weights.json").bufferedReader().use { it.readText() }
            loadRouterWeightsFromJson(json)
        }.getOrDefault(false)
        val vOk = verifierModel != null || runCatching {
            val json = context.assets.open("verifier_weights.json").bufferedReader().use { it.readText() }
            loadVerifierWeightsFromJson(json)
        }.getOrDefault(false)
        return rOk to vOk
    }

    /** Parses exported INT8 router_weights.json (callable from both Android & JVM tests). */
    fun loadRouterWeightsFromJson(jsonText: String): Boolean = runCatching {
        val root = JSONObject(jsonText)
        val intentsArr = root.getJSONArray("intents")
        val intents = List(intentsArr.length()) { intentsArr.getString(it) }
        val vocabArr = root.getJSONArray("vocab")
        val vocabMap = HashMap<String, Int>(vocabArr.length() * 2)
        for (i in 0 until vocabArr.length()) vocabMap[vocabArr.getString(i)] = i
        val scale = root.getDouble("scale").toFloat()
        val wArr = root.getJSONArray("weights_int8")
        val weights = Array(wArr.length()) { r ->
            val row = wArr.getJSONArray(r)
            ByteArray(row.length()) { c -> row.getInt(c).coerceIn(-127, 127).toByte() }
        }
        val bArr = root.getJSONArray("bias")
        val bias = FloatArray(bArr.length()) { bArr.getDouble(it).toFloat() }
        routerModel = Int8RouterModel(intents, vocabMap, scale, weights, bias)
        true
    }.getOrDefault(false)

    /** Parses exported INT8 verifier_weights.json (callable from both Android & JVM tests). */
    fun loadVerifierWeightsFromJson(jsonText: String): Boolean = runCatching {
        val root = JSONObject(jsonText)
        val inDim = root.getInt("input_dim")
        val hidDim = root.getInt("hidden_dim")
        val s1 = root.getDouble("scale1").toFloat()
        val w1Arr = root.getJSONArray("w1_int8")
        val w1 = Array(hidDim) { h ->
            val row = w1Arr.getJSONArray(h)
            ByteArray(inDim) { i -> row.getInt(i).coerceIn(-127, 127).toByte() }
        }
        val b1Arr = root.getJSONArray("b1")
        val b1 = FloatArray(hidDim) { b1Arr.getDouble(it).toFloat() }
        val s2 = root.getDouble("scale2").toFloat()
        val w2Arr = root.getJSONArray("w2_int8")
        val w2 = ByteArray(hidDim) { w2Arr.getInt(it).coerceIn(-127, 127).toByte() }
        val b2 = root.getDouble("b2").toFloat()
        verifierModel = Int8VerifierMlp(inDim, hidDim, s1, w1, b1, s2, w2, b2)
        true
    }.getOrDefault(false)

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

    private fun mapNeuralLabel(label: String): OverlayIntent = when (label.uppercase(Locale.ROOT)) {
        "WEB_RESEARCH", "SEARCH" -> OverlayIntent.SEARCH
        "DEEP_SWARM", "SWARM" -> OverlayIntent.SWARM
        "CANVAS_BUILD", "CANVAS" -> OverlayIntent.CANVAS
        "DEVICE_TOOL", "TOOL" -> OverlayIntent.TOOL
        "MEMORY_OP", "MEMORY" -> OverlayIntent.MEMORY
        "VISION_PHOTO", "VISION" -> OverlayIntent.VISION
        "VAULT_DOC", "VAULT" -> OverlayIntent.VAULT
        else -> OverlayIntent.CHAT
    }

    /** Direct neural router inference (returns null if router_weights.json has not been loaded). */
    fun classifyIntentNeural(prompt: String): Pair<OverlayIntent, Float>? {
        val model = routerModel ?: return null
        val (label, conf) = model.predict(prompt)
        return mapNeuralLabel(label) to conf
    }

    /** Layer 1: Hybrid micro-neural + deterministic intent routing & multi-step decomposition (zero reload cost). */
    fun routeAndPlan(prompt: String, currentThinking: ThinkingLevel, isVoiceCall: Boolean = false): OverlayRoutePlan {
        val lower = prompt.trim().lowercase(Locale.ROOT)
        val isMemory = Regex("\\b(remember that|don['’]t forget|save to memory|forget that|what do you remember)\\b").containsMatchIn(lower)
        val isQuickWrite = Regex("\\b(quick write|reply to this|rewrite this message|draft a reply|insert into)\\b").containsMatchIn(lower)
        val isVision = Regex("\\b(this image|this photo|this picture|attached image|ocr this|screenshot|my photos|find photo)\\b").containsMatchIn(lower)
        val isDeviceTool = Regex("\\b(calendar|schedule a meeting|set an? (?:alarm|timer|reminder)|remind me|draft an email|text |sms |missed messages|notifications)\\b").containsMatchIn(lower)
        val isCanvas = Regex("\\b(build an? (?:interactive|app|game|calculator|dashboard|chart|visualizer|simulation)|draw an?|animate)\\b").containsMatchIn(lower)
        val isSwarm = lower.startsWith("/swarm") || lower.startsWith("/gauntlet") ||
            Regex("\\b(deep research|comprehensive report|compare .* in detail)\\b").containsMatchIn(lower)
        val needsSearchRule = isSwarm || Regex("\\b(latest|today|2026|current price|news|weather|stock|who won|release notes)\\b").containsMatchIn(lower)
        val needsVaultRule = Regex("\\b(my files|my notes|my pdf|in my vault|from the document|my docs|uploaded pdf|vault documents)\\b").containsMatchIn(lower)

        val ruleIntent = when {
            isSwarm -> OverlayIntent.SWARM
            isCanvas -> OverlayIntent.CANVAS
            isQuickWrite -> OverlayIntent.QUICK_WRITE
            isVision -> OverlayIntent.VISION
            needsVaultRule -> OverlayIntent.VAULT
            isDeviceTool -> OverlayIntent.TOOL
            isMemory -> OverlayIntent.MEMORY
            needsSearchRule -> OverlayIntent.SEARCH
            else -> OverlayIntent.CHAT
        }

        val neural = classifyIntentNeural(prompt)
        val intent = if (ruleIntent != OverlayIntent.CHAT) {
            ruleIntent
        } else if (neural != null && neural.second >= 0.38f) {
            neural.first
        } else {
            OverlayIntent.CHAT
        }
        val needsSearch = needsSearchRule || intent == OverlayIntent.SEARCH || intent == OverlayIntent.SWARM
        val needsVault = needsVaultRule || intent == OverlayIntent.VAULT

        val recommendedThinking = when {
            isVoiceCall -> ThinkingLevel.OFF
            intent == OverlayIntent.SWARM || intent == OverlayIntent.CANVAS -> maxOf(currentThinking, ThinkingLevel.MED)
            intent == OverlayIntent.TOOL || intent == OverlayIntent.MEMORY || intent == OverlayIntent.VISION -> ThinkingLevel.LOW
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
            OverlayIntent.VISION -> listOf(
                "Inspect attached or matched photo via on-device ML Kit OCR & labeling",
                "Ground response strictly in detected objects, text, and metadata"
            )
            OverlayIntent.VAULT -> listOf(
                "Retrieve top Local Vault chunks via FTS4 + INT8 semantic similarity",
                "Answer directly from matched passages with document & page citations"
            )
            else -> emptyList()
        }

        val loraTag = when (intent) {
            OverlayIntent.TOOL, OverlayIntent.MEMORY, OverlayIntent.QUICK_WRITE -> "tools"
            OverlayIntent.CANVAS -> "canvas"
            OverlayIntent.SWARM, OverlayIntent.SEARCH, OverlayIntent.VAULT -> "research"
            else -> null
        }

        return OverlayRoutePlan(
            intent = intent,
            recommendedThinking = recommendedThinking,
            needsWebSearch = needsSearch,
            needsVaultSearch = needsVault,
            steps = steps,
            specialistLoraTag = loraTag,
            neuralConfidence = neural?.second ?: 0f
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

    /** Extracts the exact 16 normalized features expected by verifier_weights.json (16 -> 24 -> 1). */
    fun extractVerifierFeatures(
        prompt: String,
        answer: String,
        sources: List<WebSource> = emptyList(),
        expectCodeOrCanvas: Boolean = false
    ): FloatArray {
        val trimmed = answer.trim()
        val f = FloatArray(16)
        f[0] = (trimmed.length / 600f).coerceIn(0f, 1.5f)
        f[1] = if (trimmed.length < 20) 1f else 0f

        val pToks = Regex("[a-z0-9]{3,}").findAll(prompt.lowercase(Locale.ROOT)).map { it.value }.toSet()
        val aToks = Regex("[a-z0-9]{3,}").findAll(trimmed.lowercase(Locale.ROOT)).map { it.value }.toList()
        val aSet = aToks.toSet()
        f[2] = if (pToks.isEmpty()) 0.6f else (pToks.intersect(aSet).size.toFloat() / pToks.size.toFloat()).coerceIn(0f, 1f)

        val hasSrc = sources.isNotEmpty()
        f[3] = if (hasSrc) 1f else 0f
        if (hasSrc) {
            val ver = CitationVerifier.verify(trimmed, sources)
            f[4] = (ver.citedIndices.size.toFloat() / sources.size.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
            f[5] = (ver.strippedPhantomCount / 3f).coerceIn(0f, 1.5f)
        }

        // Trigram repetition ratio
        val words = trimmed.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size >= 6) {
            val trigrams = (0..words.size - 3).map { "${words[it]} ${words[it + 1]} ${words[it + 2]}" }
            f[6] = (1f - trigrams.toSet().size.toFloat() / trigrams.size.toFloat()).coerceIn(0f, 1f)
        }
        f[7] = if (expectCodeOrCanvas && CanvasPreviewEngine.detectCodeDefects(trimmed) != null) 1f else 0f
        val fenceCount = Regex("```").findAll(trimmed).count()
        f[8] = if (fenceCount % 2 != 0) 1f else 0f
        f[9] = if (Regex("<(?:/?think|/?tool_call|\\|im_start\\||\\|im_end\\|)>", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) 1f else 0f
        f[10] = if (Regex("\\b(as an ai language model|i cannot assist with that|i am unable to fulfill)\\b", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)) 1f else 0f
        val lastChar = trimmed.lastOrNull()
        f[11] = if (lastChar != null && lastChar in charArrayOf('.', '!', '?', ')', '`', ']', '"', '\u201D')) 1f else 0f
        val numCount = Regex("\\b\\d+(?:[.,]\\d+)?%?\\b").findAll(trimmed).count()
        f[12] = (numCount / 5f).coerceIn(0f, 1f)
        val structLines = trimmed.lines().count { l ->
            val t = l.trim()
            t.startsWith("- ") || t.startsWith("* ") || t.startsWith("#") || Regex("^\\d+\\.\\s+").containsMatchIn(t)
        }
        f[13] = (structLines / 5f).coerceIn(0f, 1f)
        f[14] = if (InlineWidgetEngine.extractAndStrip(trimmed).second.isNotEmpty()) 1f else 0f
        f[15] = if (words.isEmpty()) 0f else (words.toSet().size.toFloat() / words.size.toFloat()).coerceIn(0f, 1f)
        return f
    }

    /**
     * Layer 4: Model-agnostic Hybrid Neural + Deterministic Text Verifier & Best-of-N candidate ranker.
     * Operates purely on output text, so it improves ANY swappable small model equally.
     */
    fun scoreCandidate(
        candidateIndex: Int,
        text: String,
        sources: List<WebSource> = emptyList(),
        expectCodeOrCanvas: Boolean = false,
        prompt: String = ""
    ): CandidateScore {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return CandidateScore(candidateIndex, trimmed, 0.0, listOf("empty_output"), 0.0)

        var ruleScore = 5.0
        val defects = mutableListOf<String>()

        val rep = RepetitionGuard.checkStreaming(trimmed)
        if (rep.tripped) {
            ruleScore -= 2.2
            defects += "repetition:${rep.reason}"
        }

        val openThink = Regex("<think>", RegexOption.IGNORE_CASE).findAll(trimmed).count()
        val closeThink = Regex("</think>", RegexOption.IGNORE_CASE).findAll(trimmed).count()
        if (openThink != closeThink) {
            ruleScore -= 1.0
            defects += "unclosed_think"
        }

        if (expectCodeOrCanvas) {
            val defect = CanvasPreviewEngine.detectCodeDefects(trimmed)
            if (defect != null) {
                ruleScore -= 2.0
                defects += "code_defect:$defect"
            }
        }

        if (sources.isNotEmpty()) {
            val ver = CitationVerifier.verify(trimmed, sources)
            if (ver.strippedPhantomCount > 0) {
                ruleScore -= (ver.strippedPhantomCount * 0.4).coerceAtMost(1.5)
                defects += "hallucinated_citations:${ver.strippedPhantomCount}"
            }
        }

        if (trimmed.length < 16) {
            ruleScore -= 1.0
            defects += "too_short"
        }

        val clampedRule = ruleScore.coerceIn(0.0, 5.0)
        val neuralProb = verifierModel?.let { mlp ->
            val feats = extractVerifierFeatures(prompt, trimmed, sources, expectCodeOrCanvas)
            mlp.scoreProbability(feats)
        }
        val finalScore = if (neuralProb != null) {
            (0.55 * clampedRule + 0.45 * (neuralProb * 5.0)).coerceIn(0.0, 5.0)
        } else {
            clampedRule
        }

        return CandidateScore(candidateIndex, trimmed, finalScore, defects, neuralProb)
    }

    /** Selects the highest-scoring candidate from a Best-of-N generation pass. */
    fun selectBestCandidate(
        candidates: List<String>,
        sources: List<WebSource> = emptyList(),
        expectCodeOrCanvas: Boolean = false,
        prompt: String = ""
    ): CandidateScore {
        if (candidates.isEmpty()) return CandidateScore(0, "", 0.0, listOf("no_candidates"))
        return candidates
            .mapIndexed { idx, c -> scoreCandidate(idx, c, sources, expectCodeOrCanvas, prompt) }
            .maxByOrNull { it.score }
            ?: CandidateScore(0, candidates.first(), 0.0, listOf("fallback"))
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
