package com.blueocean.ai.engine

import com.blueocean.ai.hardware.DeviceHardwareProfile

data class ModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val role: String,
    val sizeMb: Int,
    val minRamGb: Int,
    val bundledInApk: Boolean,
    val assetPath: String? = null,
    val downloadUrl: String,
    val summary: String
)

object ModelCatalog {
    const val BUNDLED_MODEL_ID = "huihui-qwen3.5-0.8b-abliterated-q4_k_m"
    const val SWARM_ROUTER_MODEL_ID = "lfm3-1.7b-q4_k_m"
    const val FAST_2B_VOICE_MODEL_ID = "huihui-qwen3.5-2b-abliterated-q4_k_m"
    const val FLAGSHIP_4B_MODEL_ID = "huihui-qwen3.5-4b-opus-abliterated-q3_k_m"
    const val ALT_4B_ABLITERATED_Q4_MODEL_ID = "huihui-qwen3.5-4b-abliterated-q4_0"
    const val FAST_3B_VOICE_MODEL_ID = "llama-3.2-3b-instruct-abliterated-q4_0"
    const val FLAGSHIP_9B_MODEL_ID = "qwen3.5-9b-q4_0"

    val allModels: List<ModelSpec> = listOf(
        ModelSpec(
            id = BUNDLED_MODEL_ID,
            displayName = "Qwen3.5-0.8B Abliterated · Q4_K_M",
            fileName = "Huihui-Qwen3.5-0.8B-abliterated.Q4_K_M.gguf",
            role = "Fast Starter Core (Abliterated)",
            sizeMb = 503,
            minRamGb = 6,
            bundledInApk = false,
            assetPath = "models/Huihui-Qwen3.5-0.8B-abliterated.Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-0.8B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-0.8B-abliterated.Q4_K_M.gguf",
            summary = "Instant-boot starter core (~45+ tok/s) while flagship and swarm models provision automatically."
        ),
        ModelSpec(
            id = SWARM_ROUTER_MODEL_ID,
            displayName = "Liquid LFM3-1.7B · Q4_K_M",
            fileName = "LFM3-1.7B-Q4_K_M.gguf",
            role = "Swarm Worker & Tool Router",
            sizeMb = 1100,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf",
            summary = "#1 mobile tool-calling (BFCL-V4 71.4), 92.9% non-hallucination, tri-hybrid ultra-low KV."
        ),
        ModelSpec(
            id = FAST_2B_VOICE_MODEL_ID,
            displayName = "Qwen3.5-2B Abliterated · Q4_K_M",
            fileName = "Huihui-Qwen3.5-2B-abliterated.Q4_K_M.gguf",
            role = "Ultra-Fast Primary & Voice (Abliterated)",
            sizeMb = 1212,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-2B-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-2B-abliterated.Q4_K_M.gguf",
            summary = "2026-gen abliterated Qwen3.5 2B (Q4_K_M): 616 MB smaller and far faster than 3B Llama with native ChatML."
        ),
        ModelSpec(
            id = FLAGSHIP_4B_MODEL_ID,
            displayName = "Qwen3.5-4B Opus-Distilled Abliterated · Q3_K_M",
            fileName = "Huihui-Qwen3.5-4B-Claude-4.6-Opus-abliterated.Q3_K_M.gguf",
            role = "12 GB Flagship Primary (21–25 tok/s)",
            sizeMb = 2157,
            minRamGb = 12,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-Claude-4.6-Opus-abliterated-GGUF/resolve/main/Huihui-Qwen3.5-4B-Claude-4.6-Opus-abliterated.Q3_K_M.gguf",
            summary = "Abliterated & frontier-distilled 4B flagship tuned for Snapdragon 8 Gen 3 (~21–25 tok/s, natural voice & reasoning)."
        ),
        ModelSpec(
            id = FAST_3B_VOICE_MODEL_ID,
            displayName = "Llama-3.2-3B Abliterated · Q4_0",
            fileName = "Llama-3.2-3B-Instruct-abliterated.Q4_0.gguf",
            role = "Ultra-Fast Voice Core (25–29 tok/s)",
            sizeMb = 1828,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/QuantFactory/Llama-3.2-3B-Instruct-abliterated-GGUF/resolve/main/Llama-3.2-3B-Instruct-abliterated.Q4_0.gguf",
            summary = "Ultra-fast abliterated 3B model delivering 25–29 tok/s on Snapdragon 8 Gen 3 for instant voice calls."
        ),
        ModelSpec(
            id = ALT_4B_ABLITERATED_Q4_MODEL_ID,
            displayName = "Qwen3.5-4B Abliterated · i1-Q4_0",
            fileName = "Huihui-Qwen3.5-4B-abliterated.i1-Q4_0.gguf",
            role = "High-Precision 4B (19–22 tok/s)",
            sizeMb = 2432,
            minRamGb = 12,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/mradermacher/Huihui-Qwen3.5-4B-abliterated-i1-GGUF/resolve/main/Huihui-Qwen3.5-4B-abliterated.i1-Q4_0.gguf",
            summary = "Importance-matrix Q4_0 abliterated 4B for higher precision coding & analysis on 12 GB Snapdragon."
        ),
        ModelSpec(
            id = FLAGSHIP_9B_MODEL_ID,
            displayName = "Qwen3.5-9B · Q4_0",
            fileName = "Qwen3.5-9B-Q4_0.gguf",
            role = "16 GB Flagship Primary",
            sizeMb = 5380,
            minRamGb = 16,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/main/Qwen3.5-9B-Q4_0.gguf",
            summary = "Frontier 16 GB Snapdragon flagship model (1 TB S26 Ultra / OnePlus 15). GPQA-D 81.7."
        )
    )

    fun byId(id: String): ModelSpec = allModels.firstOrNull { it.id == id } ?: allModels.first()

    /**
     * Returns the lean ordered list of models to provision automatically on first start
     * for this device's RAM tier so chat and voice work immediately with minimal disk/RAM overhead:
     * 1) Fast starter core (0.8B) for immediate usability within seconds
     * 2) Device's flagship primary model (Opus-distilled abliterated 4B on 12 GB S24 Ultra, 9B on 16 GB tier)
     * Optional secondary models (like LFM3-1.7B router) remain available on demand in the catalog.
     */
    fun requiredStartupModels(profile: DeviceHardwareProfile): List<ModelSpec> {
        val ordered = LinkedHashMap<String, ModelSpec>()
        ordered[BUNDLED_MODEL_ID] = byId(BUNDLED_MODEL_ID)
        val primary = byId(profile.recommendedPrimaryModelId)
        ordered[primary.id] = primary
        return ordered.values.toList()
    }
}
