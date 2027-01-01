package com.blueocean.ai.engine

import com.blueocean.ai.hardware.DeviceHardwareProfile

data class ModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val role: String,
    val sizeMb: Int,
    val exactBytes: Long,
    val minRamGb: Int,
    val bundledInApk: Boolean,
    val assetPath: String? = null,
    val downloadUrl: String,
    val summary: String
)

/**
 * Curated 4-model Snapdragon flagship catalog (Samsung Galaxy S24/S25/S26 Ultra, 8 Gen 3 / 8 Elite):
 * - Default: HauhauCS Gemma-4-E2B Uncensored Q4_K_P (2B active / 5B total PLE — 2B speed, 5B brains)
 * - Ultra-Fast Router/Voice: Liquid LFM3-1.7B
 * - 12 GB Flagship: HauhauCS Qwen3.5-4B Uncensored
 * - 16 GB Heavyweight: HauhauCS Qwen3.5-9B Uncensored
 */
object ModelCatalog {
    const val BUNDLED_MODEL_ID = "hauhau-gemma4-e2b-uncensored-q6_k_p"
    const val LEGACY_E2B_Q4_MODEL_ID = "hauhau-gemma4-e2b-uncensored-q4_k_p"
    const val LFM3_FAST_MODEL_ID = "lfm3-1.7b-q4_k_m"
    const val SWARM_ROUTER_MODEL_ID = BUNDLED_MODEL_ID
    const val FLAGSHIP_4B_MODEL_ID = "hauhau-qwen3.5-4b-uncensored-q4_k_m"
    const val FLAGSHIP_9B_MODEL_ID = "hauhau-qwen3.5-9b-uncensored-q4_k_m"

    // Official Gemma 4 E2B MTP speculative decoding drafter (Phase 2 JNI integration)
    const val MTP_GEMMA4_E2B_FILE = "mtp-gemma-4-E2B-it.gguf"
    const val MTP_GEMMA4_E2B_URL = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/mtp-gemma-4-E2B-it.gguf"

    val allModels: List<ModelSpec> = listOf(
        ModelSpec(
            id = BUNDLED_MODEL_ID,
            displayName = "Gemma-4-E2B Uncensored · Q6_K_P",
            fileName = "Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q6_K_P.gguf",
            role = "Default Flagship Core (2B Active / 5B Total · High Precision)",
            sizeMb = 3688,
            exactBytes = 3_866_957_760L,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive/resolve/main/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q6_K_P.gguf",
            summary = "Default HauhauCS Gemma-4-E2B Uncensored Q6_K_P (7.0 BPW, 0/465 refusals, 2B active / 5B total PLE): higher-precision tool calling & reasoning at mobile speed."
        ),
        ModelSpec(
            id = LEGACY_E2B_Q4_MODEL_ID,
            displayName = "Gemma-4-E2B Uncensored · Q4_K_P",
            fileName = "Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q4_K_P.gguf",
            role = "8 GB Lightweight Core (2B Active / 5B Total)",
            sizeMb = 3290,
            exactBytes = 3_450_277_824L,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive/resolve/main/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q4_K_P.gguf",
            summary = "Lighter 4-bit HauhauCS Gemma-4-E2B Uncensored for tighter 8 GB RAM budgets."
        ),
        ModelSpec(
            id = LFM3_FAST_MODEL_ID,
            displayName = "Liquid LFM3-1.7B · Q4_K_M",
            fileName = "LFM3-1.7B-Q4_K_M.gguf",
            role = "Ultra-Fast Voice & Tool Router",
            sizeMb = 1049,
            exactBytes = 1_099_627_808L,
            minRamGb = 6,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf",
            summary = "Tri-hybrid Liquid LFM3-1.7B (~39.5 tok/s on Snapdragon): #1 mobile tool-calling (BFCL-V4 71.4) & ultra-low KV."
        ),
        ModelSpec(
            id = FLAGSHIP_4B_MODEL_ID,
            displayName = "Qwen3.5-4B Uncensored · Q4_K_M",
            fileName = "Qwen3.5-4B-Uncensored-HauhauCS-Aggressive-Q4_K_M.gguf",
            role = "12 GB Flagship Alternative",
            sizeMb = 2582,
            exactBytes = 2_707_513_696L,
            minRamGb = 12,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Qwen3.5-4B-Uncensored-HauhauCS-Aggressive/resolve/main/Qwen3.5-4B-Uncensored-HauhauCS-Aggressive-Q4_K_M.gguf",
            summary = "HauhauCS Qwen3.5-4B Uncensored (0/465 refusals, GPQA-D 75.8, MMLU-Pro 79.1): dense 4B reasoning for 12 GB Snapdragon."
        ),
        ModelSpec(
            id = FLAGSHIP_9B_MODEL_ID,
            displayName = "Qwen3.5-9B Uncensored · Q4_K_M",
            fileName = "Qwen3.5-9B-Uncensored-HauhauCS-Aggressive-Q4_K_M.gguf",
            role = "16 GB Flagship Heavyweight",
            sizeMb = 5366,
            exactBytes = 5_627_044_224L,
            minRamGb = 16,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Qwen3.5-9B-Uncensored-HauhauCS-Aggressive/resolve/main/Qwen3.5-9B-Uncensored-HauhauCS-Aggressive-Q4_K_M.gguf",
            summary = "Frontier HauhauCS Qwen3.5-9B Uncensored for 16 GB Snapdragon flagships (GPQA-D 81+): deep research & complex builds."
        )
    )

    fun isKnownModelId(id: String?): Boolean =
        !id.isNullOrBlank() && allModels.any { it.id == id }

    fun allowedFileNames(): Set<String> =
        allModels.map { it.fileName }.toSet()

    fun findById(id: String?): ModelSpec? =
        if (id.isNullOrBlank()) null else allModels.firstOrNull { it.id == id }

    fun byId(id: String): ModelSpec = findById(id) ?: allModels.first()

    /**
     * Returns the lean ordered list of models to provision automatically on first start
     * for this device's RAM tier:
     * 1) Default HauhauCS Gemma-4-E2B Uncensored · Q4_K_P (2B active / 5B total)
     * 2) Device's flagship primary model (same Gemma-4-E2B on 6–12 GB tiers; 9B on 16 GB Elite tier)
     */
    fun requiredStartupModels(profile: DeviceHardwareProfile): List<ModelSpec> {
        val ordered = LinkedHashMap<String, ModelSpec>()
        ordered[BUNDLED_MODEL_ID] = byId(BUNDLED_MODEL_ID)
        val primary = byId(profile.recommendedPrimaryModelId)
        ordered[primary.id] = primary
        return ordered.values.toList()
    }
}
