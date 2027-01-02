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
 * Curated 2-model Gemma-4-E2B Uncensored catalog (2B active / 5B total PLE):
 * - Default (Fast): HauhauCS Gemma-4-E2B Uncensored Q4_K_P (3.45 GB — fits single-session Hexagon HTP NPU)
 * - Smart (Max Precision): HauhauCS Gemma-4-E2B Uncensored Q6_K_P (3.87 GB — higher precision reasoning)
 */
object ModelCatalog {
    const val BUNDLED_MODEL_ID = "hauhau-gemma4-e2b-uncensored-q4_k_p"
    const val SMART_MODEL_ID = "hauhau-gemma4-e2b-uncensored-q6_k_p"
    const val SWARM_ROUTER_MODEL_ID = BUNDLED_MODEL_ID

    // Official Gemma 4 E2B Q4_0 MTP speculative decoding drafter (59.2 MB, shared KV cache)
    const val MTP_GEMMA4_E2B_FILE = "mtp-gemma-4-E2B-it-Q4_0.gguf"
    const val MTP_GEMMA4_E2B_URL = "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/mtp-gemma-4-E2B-it-Q4_0.gguf"

    val allModels: List<ModelSpec> = listOf(
        ModelSpec(
            id = BUNDLED_MODEL_ID,
            displayName = "Gemma-4-E2B Uncensored · Q4_K_P (Fast)",
            fileName = "Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q4_K_P.gguf",
            role = "Default Fast Core (2B Active / 5B Total · Hexagon Ready)",
            sizeMb = 3290,
            exactBytes = 3_450_277_824L,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive/resolve/main/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q4_K_P.gguf",
            summary = "Default fast HauhauCS Gemma-4-E2B Uncensored Q4_K_P (0/465 refusals, 3.45 GB): fits single-session Snapdragon Hexagon HTP NPU for maximum tok/s."
        ),
        ModelSpec(
            id = SMART_MODEL_ID,
            displayName = "Gemma-4-E2B Uncensored · Q6_K_P (Smart)",
            fileName = "Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q6_K_P.gguf",
            role = "Smart Max-Precision Core (2B Active / 5B Total · 7.0 BPW)",
            sizeMb = 3688,
            exactBytes = 3_866_957_760L,
            minRamGb = 8,
            bundledInApk = false,
            downloadUrl = "https://huggingface.co/HauhauCS/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive/resolve/main/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive-Q6_K_P.gguf",
            summary = "Smart high-precision HauhauCS Gemma-4-E2B Uncensored Q6_K_P (7.0 BPW, 0/465 refusals): deeper nuance for complex reasoning and coding."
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
     * Returns the single default model to provision automatically on first start
     * (HauhauCS Gemma-4-E2B Uncensored Q4_K_P; Smart Q6_K_P is available on demand in Model Selector).
     */
    fun requiredStartupModels(profile: DeviceHardwareProfile): List<ModelSpec> {
        val ordered = LinkedHashMap<String, ModelSpec>()
        ordered[BUNDLED_MODEL_ID] = byId(BUNDLED_MODEL_ID)
        val primary = byId(profile.recommendedPrimaryModelId)
        ordered[primary.id] = primary
        return ordered.values.toList()
    }
}
