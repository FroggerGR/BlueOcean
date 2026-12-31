package com.blueocean.ai.hardware

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.blueocean.ai.engine.ModelCatalog

enum class SnapdragonGen(
    val marketingName: String,
    val socCode: String,
    val htpArch: String,
    val peakBandwidthGbs: Double,
    val supportsInt2Fp8: Boolean,
    val hasBaseSmeOnlyGuard: Boolean,
    val optimalDecodeThreads: Int,
    val optimalBatchSize: Int,
    val optimalBatchThreads: Int = 8
) {
    SD_8_GEN_3(
        marketingName = "Snapdragon 8 Gen 3",
        socCode = "SM8650",
        htpArch = "v75",
        peakBandwidthGbs = 76.8,
        supportsInt2Fp8 = false,
        hasBaseSmeOnlyGuard = false,
        optimalDecodeThreads = 6,
        optimalBatchSize = 512,
        optimalBatchThreads = 8
    ),
    SD_8_ELITE(
        marketingName = "Snapdragon 8 Elite",
        socCode = "SM8750",
        htpArch = "v79",
        peakBandwidthGbs = 84.8,
        supportsInt2Fp8 = false,
        hasBaseSmeOnlyGuard = false,
        optimalDecodeThreads = 6,
        optimalBatchSize = 768,
        optimalBatchThreads = 8
    ),
    SD_8_ELITE_GEN_5(
        marketingName = "Snapdragon 8 Elite Gen 5",
        socCode = "SM8850",
        htpArch = "v81",
        peakBandwidthGbs = 84.8,
        supportsInt2Fp8 = true,
        hasBaseSmeOnlyGuard = true,
        optimalDecodeThreads = 6,
        optimalBatchSize = 1024,
        optimalBatchThreads = 8
    ),
    SD_8_ELITE_GEN_6(
        marketingName = "Snapdragon 8 Elite Gen 6",
        socCode = "SM8950",
        htpArch = "v85",
        peakBandwidthGbs = 84.8,
        supportsInt2Fp8 = true,
        hasBaseSmeOnlyGuard = true,
        optimalDecodeThreads = 6,
        optimalBatchSize = 1024,
        optimalBatchThreads = 8
    ),
    SD_8_ELITE_EXTREME_GEN_6(
        marketingName = "Snapdragon 8 Elite Extreme Gen 6",
        socCode = "SM8975",
        htpArch = "v85",
        peakBandwidthGbs = 113.8,
        supportsInt2Fp8 = true,
        hasBaseSmeOnlyGuard = true,
        optimalDecodeThreads = 8,
        optimalBatchSize = 1024,
        optimalBatchThreads = 8
    ),
    GENERIC_ARM64(
        marketingName = "ARM64 Flagship",
        socCode = "UNKNOWN",
        htpArch = "cpu",
        peakBandwidthGbs = 51.2,
        supportsInt2Fp8 = false,
        hasBaseSmeOnlyGuard = false,
        optimalDecodeThreads = 4,
        optimalBatchSize = 512,
        optimalBatchThreads = 6
    )
}

data class DeviceHardwareProfile(
    val socModelRaw: String,
    val generation: SnapdragonGen,
    val totalRamGb: Double,
    val is16GbTier: Boolean,
    val recommendedContextTokens: Int,
    val longFormContextTokens: Int,
    val recommendedPrimaryModelId: String,
    val useMmapDefault: Boolean
) {
    val badgeLabel: String
        get() = "${generation.marketingName} · HTP ${generation.htpArch.uppercase()}"
}

object SnapdragonProfileDetector {

    fun classifySoc(socModel: String): SnapdragonGen {
        val norm = socModel.uppercase().trim()
        return when {
            norm.contains("SM8975") || norm.contains("EXTREME GEN 6") -> SnapdragonGen.SD_8_ELITE_EXTREME_GEN_6
            norm.contains("SM8950") || norm.contains("GEN 6") -> SnapdragonGen.SD_8_ELITE_GEN_6
            norm.contains("SM8850") || norm.contains("GEN 5") -> SnapdragonGen.SD_8_ELITE_GEN_5
            norm.contains("SM8750") || norm.contains("8 ELITE") -> SnapdragonGen.SD_8_ELITE
            norm.contains("SM8650") || norm.contains("8 GEN 3") -> SnapdragonGen.SD_8_GEN_3
            else -> SnapdragonGen.GENERIC_ARM64
        }
    }

    fun buildProfile(socModel: String, totalRamBytes: Long): DeviceHardwareProfile {
        val gen = classifySoc(socModel)
        val totalRamGb = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
        val is16Gb = totalRamGb >= 14.2
        val interactiveCtx = when {
            is16Gb -> 8192
            else -> 4096
        }
        val longFormCtx = when {
            is16Gb -> 16384
            totalRamGb >= 10.5 -> 8192
            else -> 4096
        }
        val recommendedPrimary = when {
            is16Gb && gen != SnapdragonGen.SD_8_GEN_3 -> ModelCatalog.FLAGSHIP_9B_MODEL_ID
            totalRamGb >= 10.5 -> ModelCatalog.BUNDLED_MODEL_ID
            else -> ModelCatalog.BUNDLED_MODEL_ID
        }
        return DeviceHardwareProfile(
            socModelRaw = socModel.ifBlank { "UNKNOWN" },
            generation = gen,
            totalRamGb = totalRamGb,
            is16GbTier = is16Gb,
            recommendedContextTokens = interactiveCtx,
            longFormContextTokens = longFormCtx,
            recommendedPrimaryModelId = recommendedPrimary,
            useMmapDefault = totalRamGb >= 10.5
        )
    }

    fun detect(context: Context): DeviceHardwareProfile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL
        } else {
            Build.HARDWARE
        }
        return buildProfile(soc, mi.totalMem)
    }
}
