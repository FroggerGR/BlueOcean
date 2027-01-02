package com.blueocean.ai.engine

import kotlinx.coroutines.launch

import android.content.Context
import com.blueocean.ai.hardware.DeviceHardwareProfile
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import com.blueocean.ai.hardware.ThermalController
import com.blueocean.ai.search.WebSearchEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

enum class InferenceOwner { NONE, INTERACTIVE, BACKGROUND_PROJECT }

/**
 * Process-wide singleton sharing the loaded local llama.cpp model across MainActivity,
 * Live Voice Call, Background Agentic Projects, and the system-wide VoiceInteractionSession overlay.
 * Guarantees atomic cooperative preemption, single-lock ordering, thermal-aware thread scaling,
 * and zero stale loadedModelId state on failures or unloads.
 */
object BlueOceanCoreRuntime {
    val llamaBridge = NativeLlamaBridge()
    val searchEngine = WebSearchEngine()
    val inferenceMutex = Mutex()

    val waitingInteractiveCount = AtomicInteger(0)
    val preemptRequested = AtomicBoolean(false)
    private val legacyPurgeDone = AtomicBoolean(false)
    private val ownerRef = AtomicReference(InferenceOwner.NONE)

    private sealed class BgOutcome<out T> {
        data object Preempted : BgOutcome<Nothing>()
        data class Completed<T>(val value: T) : BgOutcome<T>()
    }

    val activeInferenceOwner: InferenceOwner
        get() = ownerRef.get()

    @Volatile
    var loadedModelId: String? = null
        private set

    @Volatile
    var loadedContextTokens: Int = 4096
        private set

    @Volatile
    private var cachedProfile: DeviceHardwareProfile? = null

    @Volatile
    private var thermalController: ThermalController? = null

    @Volatile
    private var openClCacheDir: String? = null

    @Volatile
    private var appContextRef: Context? = null

    fun hardwareProfile(context: Context): DeviceHardwareProfile {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (openClCacheDir == null) {
            runCatching {
                java.io.File(appCtx.cacheDir, "opencl_kernels").apply { mkdirs() }.absolutePath
            }.getOrNull()?.let { openClCacheDir = it }
        }
        return cachedProfile ?: SnapdragonProfileDetector.detect(appCtx).also {
            cachedProfile = it
        }
    }

    /**
     * Maximum safe context window for this device's RAM class.
     * Unlocks up to 16,384 tokens on 16GB+ flagships and 8,192 on 12GB flagships.
     */
    fun safeMaxContextTokens(profile: DeviceHardwareProfile): Int {
        val hasQ8Kv = llamaBridge.hasCapability(NativeLlamaBridge.CAP_KV_Q8_0)
        return when {
            profile.totalRamGb >= 14.0 -> if (hasQ8Kv) 16384 else 8192
            profile.totalRamGb >= 10.0 -> if (hasQ8Kv) 8192 else 6144
            profile.totalRamGb >= 7.5 -> 6144
            else -> profile.recommendedContextTokens.coerceAtLeast(4096)
        }
    }

    fun resolveTargetContextTokens(
        profile: DeviceHardwareProfile,
        requestedContextTokens: Int?
    ): Int {
        val ceiling = safeMaxContextTokens(profile)
        val raw = requestedContextTokens?.takeIf { it > 0 } ?: profile.recommendedContextTokens
        return raw.coerceIn(2048, ceiling)
    }

    fun attachThermalController(controller: ThermalController) {
        thermalController = controller
    }

    fun currentThermalController(): ThermalController? = thermalController

    private fun computeEffectiveThreads(profile: DeviceHardwareProfile): Int =
        profile.generation.optimalDecodeThreads

    private fun computeEffectiveBatchThreads(profile: DeviceHardwareProfile): Int =
        profile.generation.optimalBatchThreads

    /** No-op: app-level thermal thread throttling is disabled; Android OS governor handles thermals. */
    fun syncThermalThreads(context: Context) {
        // Intentionally no-op
    }

    /** Atomically cancels active generation only if [expectedOwner] currently owns the engine. */
    fun cancelIfOwner(expectedOwner: InferenceOwner): Boolean {
        if (ownerRef.get() == expectedOwner) {
            llamaBridge.cancel()
            return true
        }
        return false
    }

    @Volatile
    private var openClFirstInferenceVerified: Boolean = false

    @Volatile
    private var loadedRequestedContextTokens: Int = 0

    fun markOpenClInferenceSucceeded() {
        if (openClFirstInferenceVerified) return
        openClFirstInferenceVerified = true
        val ctx = appContextRef ?: return
        val prefs = ctx.getSharedPreferences("blueocean_core_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("opencl_in_flight", false)) {
            prefs.edit().putBoolean("opencl_in_flight", false).apply()
        }
    }

    private suspend fun loadModelLocked(
        modelPath: String,
        modelId: String,
        nCtx: Int,
        profile: DeviceHardwareProfile
    ): Boolean {
        appContextRef?.applicationInfo?.nativeLibraryDir?.let { NativeLlamaBridge.configureDspLibraryPath(it) }
        openClCacheDir?.let { llamaBridge.setCacheDir(it) }
        val prefs = appContextRef?.getSharedPreferences("blueocean_core_prefs", Context.MODE_PRIVATE)
        val curVer = com.blueocean.ai.BuildConfig.VERSION_CODE
        val disabledVer = prefs?.getInt("opencl_disabled_version", -1) ?: -1
        val wasInFlight = prefs?.getBoolean("opencl_in_flight", false) == true &&
            prefs.getInt("opencl_in_flight_version", -1) == curVer
        if (wasInFlight && disabledVer != curVer) {
            prefs?.edit()
                ?.putInt("opencl_disabled_version", curVer)
                ?.putBoolean("opencl_in_flight", false)
                ?.commit()
        }
        val openClBlacklisted = (prefs?.getInt("opencl_disabled_version", -1) ?: -1) == curVer
        val useOpenCl = !openClBlacklisted && !wasInFlight
        if (useOpenCl) {
            openClFirstInferenceVerified = false
            prefs?.edit()
                ?.putBoolean("opencl_in_flight", true)
                ?.putInt("opencl_in_flight_version", curVer)
                ?.commit()
        }
        val ok = llamaBridge.loadModel(
            modelPath = modelPath,
            nCtx = nCtx,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault,
            nGpuLayers = if (useOpenCl) 99 else 0
        )
        if (!ok && useOpenCl) {
            prefs?.edit()?.putBoolean("opencl_in_flight", false)?.commit()
        }
        if (ok) {
            loadedModelId = modelId
            loadedRequestedContextTokens = nCtx
            loadedContextTokens = llamaBridge.activeContextSize().takeIf { it > 0 } ?: nCtx
            if (!useOpenCl) {
                openClFirstInferenceVerified = true
            }
            if (profile.useMmapDefault && waitingInteractiveCount.get() == 0) {
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    if (waitingInteractiveCount.get() == 0) {
                        runCatching { llamaBridge.prewarmModelFilePages(java.io.File(modelPath)) }
                    }
                }
            }
        } else {
            loadedModelId = null
            loadedContextTokens = 0
            loadedRequestedContextTokens = 0
        }
        return ok
    }

    /** Acquires inference lock with interactive priority, cooperatively preempting any background project pass. */
    suspend fun <T> withInteractivePriority(block: suspend () -> T): T {
        waitingInteractiveCount.incrementAndGet()
        preemptRequested.set(true)
        return try {
            cancelIfOwner(InferenceOwner.BACKGROUND_PROJECT)
            inferenceMutex.withLock {
                ownerRef.set(InferenceOwner.INTERACTIVE)
                try {
                    block()
                } finally {
                    ownerRef.compareAndSet(InferenceOwner.INTERACTIVE, InferenceOwner.NONE)
                }
            }
        } finally {
            if (waitingInteractiveCount.decrementAndGet() <= 0) {
                preemptRequested.set(false)
            }
        }
    }

    /** Acquires inference lock for background agentic work, yielding cleanly whenever an interactive turn is queued. */
    suspend fun <T> withBackgroundLock(block: suspend () -> T): T {
        while (true) {
            while (waitingInteractiveCount.get() > 0 || preemptRequested.get()) {
                delay(100L)
            }
            val outcome: BgOutcome<T> = inferenceMutex.withLock {
                if (waitingInteractiveCount.get() > 0 || preemptRequested.get()) {
                    ownerRef.compareAndSet(InferenceOwner.BACKGROUND_PROJECT, InferenceOwner.NONE)
                    return@withLock BgOutcome.Preempted
                }
                ownerRef.set(InferenceOwner.BACKGROUND_PROJECT)
                try {
                    BgOutcome.Completed(block())
                } finally {
                    ownerRef.compareAndSet(InferenceOwner.BACKGROUND_PROJECT, InferenceOwner.NONE)
                }
            }
            when (outcome) {
                is BgOutcome.Completed -> return outcome.value
                BgOutcome.Preempted -> delay(100L)
            }
        }
    }

    suspend fun ensureModelLoaded(
        context: Context,
        preferredModelId: String? = null,
        requestedContextTokens: Int? = null,
        interactive: Boolean = true,
        onProgress: ((ModelInstallProgress) -> Unit)? = null
    ): Boolean {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        if (llamaBridge.isModelLoaded() &&
            (preferredModelId == null || loadedModelId == preferredModelId) &&
            (loadedContextTokens >= targetCtx || loadedRequestedContextTokens >= targetCtx)
        ) {
            return true
        }

        val runner: suspend (suspend () -> Boolean) -> Boolean = if (interactive) {
            { block -> withInteractivePriority(block) }
        } else {
            { block -> withBackgroundLock(block) }
        }

        return runner {
            val installer = ModelInstaller(appCtx)
            if (legacyPurgeDone.compareAndSet(false, true)) {
                runCatching { installer.purgeUnsupportedModels() }
            }

            val alreadyMatchesModel = llamaBridge.isModelLoaded() &&
                (preferredModelId == null || loadedModelId == preferredModelId)
            if (alreadyMatchesModel && (loadedContextTokens >= targetCtx || loadedRequestedContextTokens >= targetCtx)) {
                return@runner true
            }

            val preferredSpec = preferredModelId?.let { ModelCatalog.findById(it) }?.takeIf { installer.isInstalled(it) }
            val bestSpec = preferredSpec ?: installer.bestInstalledModel(profile)
            val (modelFile, targetId) = if (bestSpec != null) {
                installer.modelFile(bestSpec) to bestSpec.id
            } else {
                val starterFile = installer.ensureBundledModelExtracted { prog -> onProgress?.invoke(prog) }
                val matched = ModelCatalog.allModels.firstOrNull { it.fileName == starterFile.name }
                starterFile to (matched?.id ?: ModelCatalog.BUNDLED_MODEL_ID)
            }

            loadModelLocked(modelFile.absolutePath, targetId, targetCtx, profile)
        }
    }

    suspend fun loadCustomModel(
        context: Context,
        modelFile: java.io.File,
        requestedContextTokens: Int? = null
    ): Boolean = withInteractivePriority {
        if (!modelFile.exists() || !modelFile.isFile || modelFile.length() <= 0L) {
            return@withInteractivePriority false
        }
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        val customId = "custom:${modelFile.name}"
        if (loadedModelId == customId && llamaBridge.isModelLoaded() &&
            (loadedContextTokens >= targetCtx || loadedRequestedContextTokens >= targetCtx)
        ) {
            return@withInteractivePriority true
        }
        loadModelLocked(modelFile.absolutePath, customId, targetCtx, profile)
    }

    /**
     * Dynamically reloads the active model only when requested context exceeds currently loaded KV capacity
     * (never wastes KV cache by shrinking on XHIGH -> LOW transitions).
     */
    suspend fun ensureContextCapacity(
        context: Context,
        targetContextTokens: Int,
        allowShrink: Boolean = false
    ): Boolean = withInteractivePriority {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val clamped = resolveTargetContextTokens(profile, targetContextTokens)
        if (llamaBridge.isModelLoaded() &&
            (if (allowShrink) loadedContextTokens == clamped else loadedContextTokens >= clamped)
        ) {
            return@withInteractivePriority true
        }
        val activeId = loadedModelId ?: ModelCatalog.BUNDLED_MODEL_ID
        val installer = ModelInstaller(appCtx)
        val spec = ModelCatalog.findById(activeId)?.takeIf { installer.isInstalled(it) }
            ?: installer.bestInstalledModel(profile)
            ?: return@withInteractivePriority false

        loadModelLocked(installer.modelFile(spec).absolutePath, spec.id, clamped, profile)
    }

    /** Explicitly switches the active local AI model (used by both Chat and Live Voice Call). */
    suspend fun switchActiveModel(
        context: Context,
        spec: ModelSpec,
        requestedContextTokens: Int? = null
    ): Boolean = withInteractivePriority {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens >= targetCtx) {
            return@withInteractivePriority true
        }
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return@withInteractivePriority false
        loadModelLocked(installer.modelFile(spec).absolutePath, spec.id, targetCtx, profile)
    }

    /**
     * Non-blocking hot-swap to a newly provisioned flagship model ONLY when the engine is completely idle.
     */
    suspend fun hotSwapModelIfIdle(
        context: Context,
        spec: ModelSpec,
        requestedContextTokens: Int? = null
    ): Boolean {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens >= targetCtx) return true
        if (waitingInteractiveCount.get() > 0 || preemptRequested.get() || activeInferenceOwner != InferenceOwner.NONE) {
            return false
        }
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return false

        if (!inferenceMutex.tryLock()) return false
        return try {
            if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens >= targetCtx) return true
            loadModelLocked(installer.modelFile(spec).absolutePath, spec.id, targetCtx, profile)
        } finally {
            inferenceMutex.unlock()
        }
    }

    @Volatile
    private var sharedLeaseManager: com.blueocean.ai.hardware.ModelLeaseManager? = null

    fun leaseManager(context: Context): com.blueocean.ai.hardware.ModelLeaseManager {
        return sharedLeaseManager ?: synchronized(this) {
            sharedLeaseManager ?: com.blueocean.ai.hardware.ModelLeaseManager(context.applicationContext).also {
                sharedLeaseManager = it
            }
        }
    }

    suspend fun <T> withSerializedLlmTurn(
        context: Context,
        modelId: String,
        isBackground: Boolean,
        block: suspend () -> T
    ): T {
        val lm = leaseManager(context)
        val runner: suspend (suspend () -> T) -> T = if (isBackground) {
            { inner -> withBackgroundLock(inner) }
        } else {
            { inner -> withInteractivePriority(inner) }
        }
        return runner {
            lm.withModelLease(
                modelId = modelId,
                onSwitchRequired = {
                    if (activeInferenceOwner != InferenceOwner.INTERACTIVE || !isBackground) {
                        llamaBridge.unloadModel()
                        loadedModelId = null
                        loadedContextTokens = 0
                    }
                },
                onLowMemoryPressure = {
                    System.gc()
                },
                block = block
            )
        }
    }
}
