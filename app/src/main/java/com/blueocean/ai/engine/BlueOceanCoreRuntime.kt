package com.blueocean.ai.engine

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

enum class InferenceOwner { NONE, INTERACTIVE, BACKGROUND_PROJECT }

/**
 * Process-wide singleton sharing the loaded local llama.cpp model across MainActivity,
 * Live Voice Call, Background Agentic Projects, and the system-wide VoiceInteractionSession overlay.
 * Provides atomic cooperative preemption, thermal-aware Snapdragon thread scaling, dynamic
 * hardware-pushing context reloads (up to 16K on flagship 16GB Snapdragon devices), and instant
 * user-selectable model switching.
 */
object BlueOceanCoreRuntime {
    val llamaBridge = NativeLlamaBridge()
    val searchEngine = WebSearchEngine()
    val inferenceMutex = Mutex()

    val waitingInteractiveCount = AtomicInteger(0)
    val preemptRequested = AtomicBoolean(false)
    private val legacyPurgeDone = AtomicBoolean(false)

    @Volatile
    var activeInferenceOwner: InferenceOwner = InferenceOwner.NONE
        private set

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

    fun hardwareProfile(context: Context): DeviceHardwareProfile {
        return cachedProfile ?: SnapdragonProfileDetector.detect(context.applicationContext).also {
            cachedProfile = it
        }
    }

    /**
     * Maximum safe context window for this device's RAM class.
     * Unlocks 16,384 tokens on 16GB+ flagships and 8,192 tokens on 12GB flagships.
     */
    fun safeMaxContextTokens(profile: DeviceHardwareProfile): Int = when {
        profile.totalRamGb >= 14.0 -> 16384
        profile.totalRamGb >= 10.0 -> 8192
        profile.totalRamGb >= 7.5 -> 6144
        else -> profile.recommendedContextTokens.coerceAtLeast(4096)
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

    private fun computeEffectiveThreads(profile: DeviceHardwareProfile): Int {
        val base = profile.generation.optimalDecodeThreads
        return thermalController?.effectiveThreads(base) ?: base
    }

    /** Acquires inference lock with interactive priority, cooperatively preempting any background project pass. */
    suspend fun <T> withInteractivePriority(block: suspend () -> T): T {
        waitingInteractiveCount.incrementAndGet()
        preemptRequested.set(true)
        return try {
            if (activeInferenceOwner == InferenceOwner.BACKGROUND_PROJECT) {
                llamaBridge.cancel()
            }
            inferenceMutex.withLock {
                activeInferenceOwner = InferenceOwner.INTERACTIVE
                try {
                    block()
                } finally {
                    activeInferenceOwner = InferenceOwner.NONE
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
            val acquired = inferenceMutex.withLock {
                if (waitingInteractiveCount.get() > 0 || preemptRequested.get()) {
                    activeInferenceOwner = InferenceOwner.NONE
                    return@withLock null
                }
                activeInferenceOwner = InferenceOwner.BACKGROUND_PROJECT
                try {
                    block()
                } finally {
                    activeInferenceOwner = InferenceOwner.NONE
                }
            }
            if (acquired != null) return acquired
            delay(100L)
        }
    }

    suspend fun ensureModelLoaded(
        context: Context,
        preferredModelId: String? = null,
        requestedContextTokens: Int? = null,
        onProgress: ((ModelInstallProgress) -> Unit)? = null
    ): Boolean = inferenceMutex.withLock {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val installer = ModelInstaller(appCtx)
        if (legacyPurgeDone.compareAndSet(false, true)) {
            runCatching { installer.purgeUnsupportedModels() }
        }

        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        val alreadyMatchesModel = llamaBridge.isModelLoaded() &&
            (preferredModelId == null || loadedModelId == preferredModelId)
        if (alreadyMatchesModel && loadedContextTokens >= targetCtx) {
            return@withLock true
        }

        val preferredSpec = preferredModelId?.let { ModelCatalog.byId(it) }?.takeIf { installer.isInstalled(it) }
        val bestSpec = preferredSpec ?: installer.bestInstalledModel(profile)
        val (modelFile, targetId) = if (bestSpec != null) {
            installer.modelFile(bestSpec) to bestSpec.id
        } else {
            val starterFile = installer.ensureBundledModelExtracted { prog -> onProgress?.invoke(prog) }
            val matched = ModelCatalog.allModels.firstOrNull { it.fileName == starterFile.name }
            starterFile to (matched?.id ?: ModelCatalog.BUNDLED_MODEL_ID)
        }

        val ok = llamaBridge.loadModel(
            modelPath = modelFile.absolutePath,
            nCtx = targetCtx,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault
        )
        if (ok) {
            loadedModelId = targetId
            loadedContextTokens = targetCtx
        }
        ok
    }

    /**
     * Dynamically reloads the active model when the user switches to Extra High thinking
     * or raises Max Context in Settings beyond the currently loaded KV cache size.
     */
    suspend fun ensureContextCapacity(
        context: Context,
        targetContextTokens: Int
    ): Boolean = withInteractivePriority {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val clamped = resolveTargetContextTokens(profile, targetContextTokens)
        if (llamaBridge.isModelLoaded() && loadedContextTokens == clamped) {
            return@withInteractivePriority true
        }
        val activeId = loadedModelId ?: ModelCatalog.BUNDLED_MODEL_ID
        val installer = ModelInstaller(appCtx)
        val spec = ModelCatalog.byId(activeId)?.takeIf { installer.isInstalled(it) }
            ?: installer.bestInstalledModel(profile)
            ?: return@withInteractivePriority false

        val ok = llamaBridge.loadModel(
            modelPath = installer.modelFile(spec).absolutePath,
            nCtx = clamped,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault
        )
        if (ok) {
            loadedModelId = spec.id
            loadedContextTokens = clamped
        }
        ok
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
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens == targetCtx) {
            return@withInteractivePriority true
        }
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return@withInteractivePriority false
        val ok = llamaBridge.loadModel(
            modelPath = installer.modelFile(spec).absolutePath,
            nCtx = targetCtx,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault
        )
        if (ok) {
            loadedModelId = spec.id
            loadedContextTokens = targetCtx
        }
        ok
    }

    /**
     * Non-blocking hot-swap to a newly provisioned flagship model ONLY when the engine is completely idle.
     * Never interrupts an active voice call or chat generation.
     */
    suspend fun hotSwapModelIfIdle(
        context: Context,
        spec: ModelSpec,
        requestedContextTokens: Int? = null
    ): Boolean {
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val targetCtx = resolveTargetContextTokens(profile, requestedContextTokens)
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens == targetCtx) return true
        if (waitingInteractiveCount.get() > 0 || preemptRequested.get() || activeInferenceOwner != InferenceOwner.NONE) {
            return false
        }
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return false

        if (!inferenceMutex.tryLock()) return false
        return try {
            if (loadedModelId == spec.id && llamaBridge.isModelLoaded() && loadedContextTokens == targetCtx) return true
            val ok = llamaBridge.loadModel(
                modelPath = installer.modelFile(spec).absolutePath,
                nCtx = targetCtx,
                nThreads = computeEffectiveThreads(profile),
                nBatch = profile.generation.optimalBatchSize,
                useMmap = profile.useMmapDefault
            )
            if (ok) {
                loadedModelId = spec.id
                loadedContextTokens = targetCtx
            }
            ok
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
                    }
                },
                block = block
            )
        }
    }
}
