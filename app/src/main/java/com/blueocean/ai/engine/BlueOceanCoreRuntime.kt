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
 * Provides atomic cooperative preemption, thermal-aware Snapdragon thread scaling, and instant
 * user-selectable model switching so Voice Call works with whichever local AI model is installed.
 */
object BlueOceanCoreRuntime {
    val llamaBridge = NativeLlamaBridge()
    val searchEngine = WebSearchEngine()
    val inferenceMutex = Mutex()

    val waitingInteractiveCount = AtomicInteger(0)
    val preemptRequested = AtomicBoolean(false)

    @Volatile
    var activeInferenceOwner: InferenceOwner = InferenceOwner.NONE
        private set

    @Volatile
    var loadedModelId: String? = null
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
        onProgress: ((ModelInstallProgress) -> Unit)? = null
    ): Boolean = inferenceMutex.withLock {
        if (llamaBridge.isModelLoaded() && (preferredModelId == null || loadedModelId == preferredModelId)) {
            return@withLock true
        }
        val appCtx = context.applicationContext
        val profile = hardwareProfile(appCtx)
        val installer = ModelInstaller(appCtx)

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
            nCtx = profile.recommendedContextTokens,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault
        )
        if (ok) {
            loadedModelId = targetId
        }
        ok
    }

    /** Explicitly switches the active local AI model (used by both Chat and Live Voice Call). */
    suspend fun switchActiveModel(context: Context, spec: ModelSpec): Boolean = withInteractivePriority {
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded()) return@withInteractivePriority true
        val appCtx = context.applicationContext
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return@withInteractivePriority false
        val profile = hardwareProfile(appCtx)
        val ok = llamaBridge.loadModel(
            modelPath = installer.modelFile(spec).absolutePath,
            nCtx = profile.recommendedContextTokens,
            nThreads = computeEffectiveThreads(profile),
            nBatch = profile.generation.optimalBatchSize,
            useMmap = profile.useMmapDefault
        )
        if (ok) {
            loadedModelId = spec.id
        }
        ok
    }

    /**
     * Non-blocking hot-swap to a newly provisioned flagship model ONLY when the engine is completely idle.
     * Never interrupts an active voice call or chat generation.
     */
    suspend fun hotSwapModelIfIdle(context: Context, spec: ModelSpec): Boolean {
        if (loadedModelId == spec.id && llamaBridge.isModelLoaded()) return true
        if (waitingInteractiveCount.get() > 0 || preemptRequested.get() || activeInferenceOwner != InferenceOwner.NONE) {
            return false
        }
        val appCtx = context.applicationContext
        val installer = ModelInstaller(appCtx)
        if (!installer.isInstalled(spec)) return false

        if (!inferenceMutex.tryLock()) return false
        return try {
            if (loadedModelId == spec.id && llamaBridge.isModelLoaded()) return true
            val profile = hardwareProfile(appCtx)
            val ok = llamaBridge.loadModel(
                modelPath = installer.modelFile(spec).absolutePath,
                nCtx = profile.recommendedContextTokens,
                nThreads = computeEffectiveThreads(profile),
                nBatch = profile.generation.optimalBatchSize,
                useMmap = profile.useMmapDefault
            )
            if (ok) {
                loadedModelId = spec.id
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
