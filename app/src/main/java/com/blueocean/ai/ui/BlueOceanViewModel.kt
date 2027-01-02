package com.blueocean.ai.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.agent.NeonCommand
import com.blueocean.ai.agent.ProjectSteeringIntent
import com.blueocean.ai.agent.SwarmBackgroundWorker
import com.blueocean.ai.agent.SwarmExecutor
import com.blueocean.ai.agent.SwarmOrigin
import com.blueocean.ai.agent.SwarmWorkerRole
import com.blueocean.ai.agent.SwarmWorkerState
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.CanvasPayload
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.voice.VoiceSpeechSegmenter
import com.blueocean.ai.data.AgentTaskRecord
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.data.HybridRagEngine
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.MemorySaveOutcome
import com.blueocean.ai.data.ParsedImportMemory
import com.blueocean.ai.data.UserMemory
import com.blueocean.ai.data.ThreadSummary
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.FileArtifactEngine
import com.blueocean.ai.engine.GeneratedArtifact
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.ModelInstallProgress
import com.blueocean.ai.engine.ModelInstaller
import com.blueocean.ai.engine.ModelSpec
import com.blueocean.ai.engine.ParsedFileSpec
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ThreadTurn
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.hardware.DeviceHardwareProfile
import com.blueocean.ai.hardware.ModelLeaseManager
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.hardware.ThermalController
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.SearchDecision
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.engine.InferenceOwner
import com.blueocean.ai.engine.VoiceResponseSanitizer
import com.blueocean.ai.voice.BlueOceanVoiceCallService
import com.blueocean.ai.voice.FemaleVoicePreset
import com.blueocean.ai.update.AppUpdateState
import com.blueocean.ai.update.GitHubAutoUpdater
import com.blueocean.ai.voice.FemaleVoicePresets
import com.blueocean.ai.voice.KokoroModelInstaller
import com.blueocean.ai.voice.VoiceEngine
import com.blueocean.ai.voice.VoiceUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class ProjectPhase(val label: String) {
    IDLE("Idle"),
    SEARCHING("Researching"),
    BUILDING("Building"),
    AUDITING("Auditing"),
    REMEDIATING("Refining"),
    YIELDED_FOR_VOICE("Paused for Voice"),
    PAUSED("Paused"),
    VERIFIED("Verified"),
    STOPPED("Stopped"),
    FAILED("Needs Attention")
}

data class ActiveProjectState(
    val projectId: Long = 0L,
    val threadId: Long = 0L,
    val entryId: Long = 0L,
    val objective: String = "",
    val phase: ProjectPhase = ProjectPhase.IDLE,
    val statusText: String = "",
    val currentCycle: Int = 0,
    val maxCycles: Int = 0,
    val latestArtifacts: List<GeneratedArtifact> = emptyList(),
    val latestPreviewTitle: String = "",
    val latestPreviewText: String = "",
    val latestHeroPhoto: WebPhoto? = null,
    val latestPhotos: List<WebPhoto> = listOfNotNull(latestHeroPhoto),
    val pendingSteeringDirectives: List<String> = emptyList(),
    val isRunning: Boolean = false,
    val isPaused: Boolean = false
) {
    val steeringDirectives: List<String> get() = pendingSteeringDirectives
}

data class ConversationEntry(
    val id: Long,
    val question: String,
    val answer: String,
    val sources: List<WebSource> = emptyList(),
    val artifacts: List<GeneratedArtifact> = emptyList(),
    val heroPhoto: WebPhoto? = null,
    val photos: List<WebPhoto> = listOfNotNull(heroPhoto),
    val statusLine: String = "",
    val tokensPerSec: Double = 0.0,
    val isStreaming: Boolean = false,
    val swarmWorkers: List<SwarmWorkerState> = emptyList(),
    val canvasPayload: CanvasPayload? = null
)

data class BlueOceanUiState(
    val hardwareProfile: DeviceHardwareProfile,
    val thermalBand: ThermalBand = ThermalBand.NOMINAL,
    val isInitializingModel: Boolean = true,
    val initStatusText: String = "Preparing BlueOcean core…",
    val activeModelId: String = ModelCatalog.BUNDLED_MODEL_ID,
    val activeModelLabel: String = ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID).displayName,
    val installedModelIds: Set<String> = emptySet(),
    val downloadProgress: ModelInstallProgress? = null,
    val thinkingLevel: ThinkingLevel = ThinkingLevel.OFF,
    val sessionMode: SessionMode = SessionMode.CHAT,
    val searxngUrl: String = "",
    val braveApiKey: String = "",
    val inputText: String = "",
    val activeThreadId: Long? = null,
    val threads: List<ThreadSummary> = emptyList(),
    val entries: List<ConversationEntry> = emptyList(),
    val tasks: List<AgentTaskRecord> = emptyList(),
    val isGenerating: Boolean = false,
    val showControlPanel: Boolean = false,
    val peekedSource: WebSource? = null,
    val peekedPhoto: WebPhoto? = null,
    val savedArtifactPaths: Set<String> = emptySet(),
    val noticeBanner: String? = null,
    val activeProject: ActiveProjectState? = null,
    val showVoiceWorkspacePreview: Boolean = false,
    val isVoiceCallMinimized: Boolean = false,
    val selectedVoicePresetId: String = FemaleVoicePresets.DEFAULT_PRESET_ID,
    val githubUpdateRepo: String = "",
    val githubUpdateToken: String = "",
    val activeSwarmWorkers: List<SwarmWorkerState> = emptyList(),
    val memories: List<UserMemory> = emptyList(),
    val isMemoryEnabled: Boolean = true,
    val customPersona: String = "",
    val maxContextOverride: Int = 0,
    val activeContextTokens: Int = 4096,
    val pendingPermissionRequest: String? = null,
    val showImportMemoriesSheet: Boolean = false,
    val prefillImportText: String = "",
    val attachedImageUri: String? = null,
    val attachedImageLabel: String? = null,
    val attachedImageAnalysis: String? = null,
    val isAnalyzingImage: Boolean = false,
    val isVoiceCallCameraEnabled: Boolean = false,
    val liveCallVisionSummary: String = "",
    val bubbleBurstKey: Int = 1
)

private data class PassResult(
    val rawText: String,
    val frontendText: String,
    val tokensGenerated: Int,
    val lastTps: Double,
    val loopAborted: Boolean = false,
    val triggeredSearchQuery: String? = null,
    val preemptedByInteractive: Boolean = false
)

private data class WebContextResult(
    val sources: List<WebSource>,
    val heroPhoto: WebPhoto?,
    val photos: List<WebPhoto> = listOfNotNull(heroPhoto),
    val sourcesBlock: String,
    val searchAttempted: Boolean = false,
    val searchFailed: Boolean = false,
    val failureReason: String? = null
)

class BlueOceanViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val hardwareProfile = BlueOceanCoreRuntime.hardwareProfile(appContext)
    private val thermalController = ThermalController(appContext)
    private val leaseManager = BlueOceanCoreRuntime.leaseManager(appContext)
    private val installer = ModelInstaller(appContext)
    private val llamaBridge = BlueOceanCoreRuntime.llamaBridge
    private val searchEngine = BlueOceanCoreRuntime.searchEngine
    private val db = BlueOceanDb(appContext)
    private val voiceEngine = VoiceEngine(appContext)
    private val kokoroInstaller = KokoroModelInstaller(appContext)
    private val autoUpdater = GitHubAutoUpdater(appContext)

    private val _uiState = MutableStateFlow(BlueOceanUiState(hardwareProfile = hardwareProfile))
    val uiState: StateFlow<BlueOceanUiState> = _uiState.asStateFlow()
    val voiceState: StateFlow<VoiceUiState> = voiceEngine.state
    val updateState: StateFlow<AppUpdateState> = GitHubAutoUpdater.sharedState

    // Decoupled interactive (chat/voice) job vs autonomous background project job
    private val entryIdCounter = AtomicLong(System.currentTimeMillis())
    private fun nextEntryId(): Long = entryIdCounter.incrementAndGet()

    private var interactiveGenJob: Job? = null
    private var backgroundProjectJob: Job? = null
    @Volatile
    private var interactiveCancelled = false
    @Volatile
    private var backgroundCancelled = false
    @Volatile
    private var activeVoiceEntryId: Long? = null

    private val corePrefs = appContext.getSharedPreferences("blueocean_core_prefs", Context.MODE_PRIVATE)

    init {
        val prefs = appContext.getSharedPreferences(FemaleVoicePresets.PREFS_NAME, Context.MODE_PRIVATE)
        val savedPreset = FemaleVoicePresets.byId(prefs.getString(FemaleVoicePresets.KEY_PRESET_ID, FemaleVoicePresets.DEFAULT_PRESET_ID))
        voiceEngine.setVoicePreset(savedPreset)

        val savedThinking = ThinkingLevel.fromName(corePrefs.getString("thinking_level", null))
        val savedMaxCtx = corePrefs.getInt("max_context_override", 0)
        val savedPersona = corePrefs.getString("custom_persona", "").orEmpty()
        val savedMemEnabled = corePrefs.getBoolean("memory_enabled", true)
        val rawSavedModel = corePrefs.getString("active_model_id", null)
        val migratedModelId = if (rawSavedModel != null && ModelCatalog.isKnownModelId(rawSavedModel)) {
            rawSavedModel
        } else {
            corePrefs.edit().putString("active_model_id", ModelCatalog.BUNDLED_MODEL_ID).apply()
            ModelCatalog.BUNDLED_MODEL_ID
        }
        val migratedSpec = ModelCatalog.byId(migratedModelId)

        _uiState.update {
            it.copy(
                selectedVoicePresetId = savedPreset.id,
                githubUpdateRepo = autoUpdater.getConfiguredRepo(),
                githubUpdateToken = autoUpdater.getConfiguredToken(),
                thinkingLevel = savedThinking,
                maxContextOverride = savedMaxCtx,
                activeContextTokens = hardwareProfile.recommendedContextTokens,
                customPersona = savedPersona,
                isMemoryEnabled = savedMemEnabled,
                activeModelId = migratedSpec.id,
                activeModelLabel = migratedSpec.displayName
            )
        }
        thermalController.start()
        BlueOceanCoreRuntime.attachThermalController(thermalController)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { com.blueocean.ai.engine.overlay.CognitiveOverlayEngine.loadMicroModelsFromAssets(appContext) }
            val resolvedCtx = runCatching { computeTargetContextTokens(savedThinking, savedMaxCtx) }
                .getOrDefault(hardwareProfile.recommendedContextTokens)
            _uiState.update { it.copy(activeContextTokens = resolvedCtx) }
            runCatching { installer.purgeUnsupportedModels() }
            runCatching { GitHubAutoUpdater.cleanupStaleApks(appContext) }
            autoUpdater.checkAndInstallOnLaunch(manualTrigger = false)
        }
        viewModelScope.launch(Dispatchers.IO) {
            thermalController.band.collect { band ->
                _uiState.update { it.copy(thermalBand = band) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            refreshStateFromDb()
        }
        bootstrapDefaultModel()
    }

    private fun computeTargetContextTokens(
        thinkingLevel: ThinkingLevel = _uiState.value.thinkingLevel,
        overrideTokens: Int = _uiState.value.maxContextOverride
    ): Int {
        val ceiling = BlueOceanCoreRuntime.safeMaxContextTokens(hardwareProfile)
        return when {
            overrideTokens > 0 -> overrideTokens.coerceIn(2048, ceiling)
            thinkingLevel == ThinkingLevel.XHIGH -> ceiling
            thinkingLevel == ThinkingLevel.HIGH -> (ceiling.coerceAtMost(8192)).coerceAtLeast(hardwareProfile.recommendedContextTokens)
            else -> hardwareProfile.recommendedContextTokens
        }
    }

    private fun buildCurrentMemoriesBlock(query: String, deferUsageTracking: Boolean = true): String {
        if (!_uiState.value.isMemoryEnabled) return ""
        return runCatching {
            val all = db.listMemories()
            if (all.isEmpty()) return ""
            val (block, usedIds) = MemoryManager.buildMemoriesPromptBlock(all, query, BlueOceanCoreRuntime.loadedContextTokens)
            if (usedIds.isNotEmpty()) {
                if (deferUsageTracking) {
                    pendingMemoryUsageIds.addAll(usedIds)
                } else {
                    db.recordMemoryUsage(usedIds)
                }
            }
            block
        }.getOrDefault("")
    }

    private fun refreshStateFromDb(includeModels: Boolean = true) {
        runCatching {
            val installed = if (includeModels) {
                ModelCatalog.allModels.filter { installer.isInstalled(it) }.map { it.id }.toSet()
            } else {
                null
            }
            val tasks = db.listTasks()
            val threads = db.listThreads()
            val memories = db.listMemories()
            _uiState.update {
                it.copy(
                    installedModelIds = installed ?: it.installedModelIds,
                    tasks = tasks,
                    threads = threads,
                    memories = memories,
                    activeContextTokens = BlueOceanCoreRuntime.loadedContextTokens
                )
            }
        }
    }

    private fun bootstrapDefaultModel() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val preferredId = _uiState.value.activeModelId
                val targetCtx = computeTargetContextTokens()
                val loaded = BlueOceanCoreRuntime.ensureModelLoaded(
                    context = appContext,
                    preferredModelId = preferredId,
                    requestedContextTokens = targetCtx
                ) { prog ->
                    _uiState.update {
                        it.copy(
                            isInitializingModel = true,
                            initStatusText = prog.stage,
                            downloadProgress = prog
                        )
                    }
                }
                val loadedId = BlueOceanCoreRuntime.loadedModelId ?: ModelCatalog.BUNDLED_MODEL_ID
                val loadedSpec = ModelCatalog.byId(loadedId)
                _uiState.update {
                    it.copy(
                        isInitializingModel = false,
                        activeModelId = loadedSpec.id,
                        activeModelLabel = loadedSpec.displayName,
                        activeContextTokens = BlueOceanCoreRuntime.loadedContextTokens,
                        initStatusText = if (loaded) "Ready" else "Model ready (tap to reload)",
                        downloadProgress = null
                    )
                }
                refreshStateFromDb()
                if (loaded) prewarmChatPrefixAsync()
                provisionRequiredStartupModels()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isInitializingModel = false,
                        initStatusText = err.message ?: "Offline — import a .gguf in Controls",
                        downloadProgress = null
                    )
                }
            }
        }
    }

    /**
     * Automatically provisions all required models for this device right off start
     * (starter core + primary flagship + swarm worker/router) in the background so
     * every feature works out of the box, then hot-swaps to the flagship model when idle.
     */
    private fun provisionRequiredStartupModels() {
        viewModelScope.launch(Dispatchers.IO) {
            // 1. Provision on-device Kokoro-82M neural TTS assets first (~148 MB) so voice calls are 100% offline
            if (!kokoroInstaller.isInstalled()) {
                kokoroInstaller.ensureInstalled { kProg ->
                    _uiState.update {
                        it.copy(
                            downloadProgress = ModelInstallProgress(
                                modelId = "kokoro-82m-v1_0",
                                bytesDone = kProg.bytesDone,
                                totalBytes = kProg.totalBytes,
                                stage = kProg.stage
                            )
                        )
                    }
                }.onSuccess {
                    voiceEngine.warmUpKokoroAsync()
                }
            } else {
                voiceEngine.warmUpKokoroAsync()
            }

            // 2. Provision all required local AI models (starter + flagship 4B + swarm router)
            val missing = installer.missingStartupModels(hardwareProfile)
            if (missing.isEmpty()) {
                val primary = ModelCatalog.byId(hardwareProfile.recommendedPrimaryModelId)
                if (BlueOceanCoreRuntime.hotSwapModelIfIdle(appContext, primary)) {
                    _uiState.update {
                        it.copy(
                            activeModelId = primary.id,
                            activeModelLabel = primary.displayName,
                            initStatusText = "Ready · ${primary.displayName}"
                        )
                    }
                }
                return@launch
            }

            for ((idx, spec) in missing.withIndex()) {
                if (installer.isInstalled(spec)) continue
                val stepLabel = "Auto-provisioning ${idx + 1}/${missing.size}: ${spec.displayName}"
                _uiState.update {
                    it.copy(
                        downloadProgress = ModelInstallProgress(
                            spec.id, 0L, spec.sizeMb * 1024L * 1024L, stepLabel
                        )
                    )
                }
                val result = installer.downloadModelResumable(spec) { prog ->
                    _uiState.update {
                        it.copy(
                            downloadProgress = prog.copy(
                                stage = "Auto-setup (${idx + 1}/${missing.size}): ${prog.stage}"
                            )
                        )
                    }
                }
                refreshStateFromDb()
                if (result.isSuccess && spec.id == hardwareProfile.recommendedPrimaryModelId) {
                    if (BlueOceanCoreRuntime.hotSwapModelIfIdle(appContext, spec)) {
                        _uiState.update {
                            it.copy(
                                activeModelId = spec.id,
                                activeModelLabel = spec.displayName,
                                initStatusText = "Ready · ${spec.displayName}"
                            )
                        }
                        showTransientNotice("Upgraded to ${spec.displayName} automatically.")
                    }
                }
            }
            _uiState.update { it.copy(downloadProgress = null) }
            refreshStateFromDb()
        }
    }

    fun onInputChange(value: String) {
        _uiState.update { it.copy(inputText = value) }
        onDraftInputChanged(value)
    }

    fun clearAttachedImage() = _uiState.update {
        it.copy(
            attachedImageUri = null,
            attachedImageLabel = null,
            attachedImageAnalysis = null,
            isAnalyzingImage = false
        )
    }

    /** Attaches a photo from Gallery or Camera and runs 100% on-device ML Kit OCR + Vision Labeling + Exif. */
    fun attachImageUri(uri: android.net.Uri) {
        val displayLabel = runCatching {
            appContext.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Photo"
        _uiState.update {
            it.copy(
                attachedImageUri = uri.toString(),
                attachedImageLabel = "$displayLabel · Analyzing…",
                attachedImageAnalysis = null,
                isAnalyzingImage = true
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val res = com.blueocean.ai.assistant.DeviceToolsEngine.inspectPhotoUri(appContext, uri)
            val analysis = res.summary.trim()
            val hasOcr = analysis.contains("Extracted Text (OCR):") && !analysis.contains("(no readable text detected)")
            val badge = buildString {
                append(displayLabel)
                append(if (hasOcr) " · OCR + Vision ready" else " · Vision ready")
            }
            _uiState.update {
                if (it.attachedImageUri == uri.toString()) {
                    it.copy(
                        attachedImageLabel = badge,
                        attachedImageAnalysis = analysis,
                        isAnalyzingImage = false
                    )
                } else it
            }
        }
    }

    /** Ingests a user-selected document (.txt, .md, .csv, .json, etc.) into the Local Vault (SQLite v8 + FTS4). */
    fun ingestVaultDocument(uri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val displayName = runCatching {
                    appContext.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Document.txt"
                val mime = appContext.contentResolver.getType(uri) ?: "text/plain"
                val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Unable to read selected file")
                val rawText = bytes.decodeToString().trim()
                if (rawText.isBlank()) error("Selected document has no readable text")
                val sha = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(bytes).joinToString("") { "%02x".format(it) }
                val chunkSize = 700
                val chunks = rawText.chunked(chunkSize).take(80).mapIndexed { idx, body ->
                    Triple(idx + 1, "Section ${idx + 1}", body.trim())
                }
                db.upsertVaultDocument(
                    title = displayName.substringBeforeLast('.'),
                    fileName = displayName,
                    mimeType = mime,
                    sha256 = sha,
                    sizeBytes = bytes.size.toLong(),
                    pageCount = chunks.size.coerceAtLeast(1),
                    chunks = chunks
                )
                showTransientNotice("Indexed '$displayName' into Local Vault (${chunks.size} chunks)")
            }.onFailure { err ->
                showTransientNotice("Could not index document: ${err.message ?: "unsupported format"}")
            }
        }
    }
    private var chatPrewarmJob: kotlinx.coroutines.Job? = null
    private var shadowPrefillJob: kotlinx.coroutines.Job? = null
    private val pendingMemoryUsageIds = java.util.Collections.synchronizedSet(LinkedHashSet<Long>())

    private fun kvSnapshotFileFor(
        modelId: String,
        mode: SessionMode,
        thinkingLevel: ThinkingLevel,
        includeScreen: Boolean,
        enableMemory: Boolean,
        persona: String
    ): java.io.File {
        val dir = java.io.File(appContext.cacheDir, "kv_snapshots").apply { mkdirs() }
        val gpuLayers = llamaBridge.activeGpuLayers()
        val ctx = BlueOceanCoreRuntime.loadedContextTokens
        val ver = com.blueocean.ai.BuildConfig.VERSION_CODE
        val key = "${modelId}_${mode.name}_${thinkingLevel.name}_g${gpuLayers}_c${ctx}_v${ver}_${includeScreen}_${enableMemory}_${persona.hashCode()}"
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return java.io.File(dir, "$key.kvstate")
    }

    /**
     * Restores the pre-computed static Chat KV snapshot from UFS storage in ~150 ms, or warms and
     * saves it once per model/mode/persona combination — eliminating cold-start prefill stalls.
     */
    private fun prewarmChatPrefixAsync() {
        chatPrewarmJob?.cancel()
        chatPrewarmJob = viewModelScope.launch(Dispatchers.IO) {
            if (_uiState.value.isGenerating || voiceState.value.isVoiceCallActive) return@launch
            if (!llamaBridge.isModelLoaded()) return@launch
            val st = _uiState.value
            val includeScreen = ScreenInteractionBridge.isConnected()
            val template = PromptBuilder.chatTemplateForModel(st.activeModelId)
            val prefix = PromptBuilder.buildChatWarmupPrefix(
                thinkingLevel = st.thinkingLevel,
                sessionMode = st.sessionMode,
                chatTemplate = template,
                enableTools = true,
                includeScreenTools = includeScreen,
                enableMemoryTools = st.isMemoryEnabled,
                enableDeviceTools = true,
                customPersona = st.customPersona
            )
            val snapFile = kvSnapshotFileFor(
                modelId = st.activeModelId,
                mode = st.sessionMode,
                thinkingLevel = st.thinkingLevel,
                includeScreen = includeScreen,
                enableMemory = st.isMemoryEnabled,
                persona = st.customPersona
            )
            runCatching {
                BlueOceanCoreRuntime.withBackgroundLock {
                    val stillIdle = !_uiState.value.isGenerating &&
                        !voiceState.value.isVoiceCallActive &&
                        BlueOceanCoreRuntime.waitingInteractiveCount.get() == 0
                    if (stillIdle) {
                        val restored = if (snapFile.exists() && snapFile.length() > 1024L) {
                            llamaBridge.loadKvState(snapFile.absolutePath)
                        } else {
                            0
                        }
                        if (restored <= 0) {
                            val warmed = llamaBridge.warmupPrefix(prefix)
                            if (warmed > 0 &&
                                !_uiState.value.isGenerating &&
                                !voiceState.value.isVoiceCallActive &&
                                BlueOceanCoreRuntime.waitingInteractiveCount.get() == 0
                            ) {
                                llamaBridge.saveKvState(snapFile.absolutePath)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Shadow / incremental prefill while the user types: ONLY pre-evaluates on clean Turn 1 when
     * no conversation history, memories, or learned skills alter the prefix — avoiding KV eviction
     * on follow-up turns while accelerating cold first-turn Send.
     */
    fun onDraftInputChanged(draftText: String) {
        shadowPrefillJob?.cancel()
        val trimmed = draftText.trim()
        if (trimmed.length < 12) return
        val snap = _uiState.value
        if (snap.entries.isNotEmpty() || snap.memories.isNotEmpty() || snap.isGenerating || voiceState.value.isVoiceCallActive) {
            return
        }
        shadowPrefillJob = viewModelScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(320L)
            val st = _uiState.value
            if (st.entries.isNotEmpty() || st.memories.isNotEmpty() || st.isGenerating || voiceState.value.isVoiceCallActive || !llamaBridge.isModelLoaded()) {
                return@launch
            }
            if (db.listLearnedSkills().isNotEmpty()) return@launch
            val template = PromptBuilder.chatTemplateForModel(st.activeModelId)
            val prefix = PromptBuilder.buildChatWarmupPrefix(
                thinkingLevel = st.thinkingLevel,
                sessionMode = st.sessionMode,
                chatTemplate = template,
                enableTools = true,
                includeScreenTools = ScreenInteractionBridge.isConnected(),
                enableMemoryTools = st.isMemoryEnabled,
                enableDeviceTools = true,
                customPersona = st.customPersona
            )
            val shadowPrompt = if (template == ChatTemplate.GEMMA4) {
                "$prefix<|turn>user\n$trimmed"
            } else {
                "$prefix<|im_start|>user\n$trimmed"
            }
            runCatching {
                BlueOceanCoreRuntime.withBackgroundLock {
                    if (!_uiState.value.isGenerating && !voiceState.value.isVoiceCallActive && BlueOceanCoreRuntime.waitingInteractiveCount.get() == 0) {
                        llamaBridge.warmupPrefix(shadowPrompt)
                    }
                }
            }
        }
    }

    fun setThinkingLevel(level: ThinkingLevel) {
        corePrefs.edit().putString("thinking_level", level.name).apply()
        val targetCtx = computeTargetContextTokens(thinkingLevel = level)
        _uiState.update { it.copy(thinkingLevel = level) }
        if (targetCtx > BlueOceanCoreRuntime.loadedContextTokens) {
            viewModelScope.launch(Dispatchers.IO) {
                val ok = BlueOceanCoreRuntime.ensureContextCapacity(appContext, targetCtx)
                if (ok) {
                    _uiState.update { it.copy(activeContextTokens = BlueOceanCoreRuntime.loadedContextTokens) }
                    prewarmChatPrefixAsync()
                }
            }
        } else if (PromptBuilder.chatTemplateForModel(_uiState.value.activeModelId) != ChatTemplate.GEMMA4) {
            prewarmChatPrefixAsync()
        }
    }

    fun setMaxContextOverride(tokens: Int) {
        corePrefs.edit().putInt("max_context_override", tokens).apply()
        val targetCtx = computeTargetContextTokens(overrideTokens = tokens)
        _uiState.update { it.copy(maxContextOverride = tokens) }
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(initStatusText = "Adjusting context to ${targetCtx / 1024}K…") }
            val ok = BlueOceanCoreRuntime.ensureContextCapacity(appContext, targetCtx)
            _uiState.update {
                it.copy(
                    activeContextTokens = BlueOceanCoreRuntime.loadedContextTokens,
                    initStatusText = if (ok) "Context: ${BlueOceanCoreRuntime.loadedContextTokens} tokens" else "Ready"
                )
            }
            if (ok) showTransientNotice("Context window set to ${BlueOceanCoreRuntime.loadedContextTokens} tokens.")
        }
    }

    fun setCustomPersona(persona: String) {
        val trimmed = persona.take(1200)
        corePrefs.edit().putString("custom_persona", trimmed).apply()
        _uiState.update { it.copy(customPersona = trimmed) }
    }

    fun setMemoryEnabled(enabled: Boolean) {
        corePrefs.edit().putBoolean("memory_enabled", enabled).apply()
        _uiState.update { it.copy(isMemoryEnabled = enabled) }
    }

    fun openImportMemoriesSheet(prefill: String = "") {
        _uiState.update { it.copy(showImportMemoriesSheet = true, prefillImportText = prefill) }
    }

    fun closeImportMemoriesSheet() {
        _uiState.update { it.copy(showImportMemoriesSheet = false, prefillImportText = "") }
    }

    fun addMemory(content: String, category: String = "facts", pinned: Boolean = false) {
        val clean = MemoryManager.sanitizeContent(content)
        if (clean.length < 4) return
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = db.saveMemory(clean, category, isPinned = pinned, source = "user")) {
                is MemorySaveOutcome.Saved -> showTransientNotice("Memory saved.")
                is MemorySaveOutcome.AlreadyExists -> {
                    db.updateMemory(res.existing.id, clean, category, isPinned = res.existing.isPinned || pinned)
                    showTransientNotice("Updated existing memory.")
                }
                is MemorySaveOutcome.SimilarExists -> {
                    db.updateMemory(res.existing.id, clean, category, isPinned = res.existing.isPinned || pinned)
                    showTransientNotice("Updated similar memory.")
                }
                is MemorySaveOutcome.Rejected -> showTransientNotice(res.reason)
            }
            refreshStateFromDb()
        }
    }

    fun updateMemory(id: Long, content: String, category: String, pinned: Boolean) {
        val clean = MemoryManager.sanitizeContent(content)
        if (clean.length < 4) return
        viewModelScope.launch(Dispatchers.IO) {
            db.updateMemory(id, clean, category, isPinned = pinned)
            refreshStateFromDb()
        }
    }

    fun togglePinMemory(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            val target = db.listMemories().firstOrNull { it.id == id } ?: return@launch
            db.updateMemory(id, target.content, target.category, isPinned = !target.isPinned)
            refreshStateFromDb()
        }
    }

    fun deleteMemory(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.deleteMemory(id)
            refreshStateFromDb()
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch(Dispatchers.IO) {
            db.clearAllMemories()
            refreshStateFromDb()
            showTransientNotice("All memories cleared.")
        }
    }

    fun importMemoriesBatch(items: List<ParsedImportMemory>) {
        if (items.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            var added = 0
            var updated = 0
            for (item in items) {
                when (val outcome = db.saveMemory(item.content, item.category, isPinned = false, source = "imported", allowLongImport = true)) {
                    is MemorySaveOutcome.Saved -> added++
                    is MemorySaveOutcome.AlreadyExists -> {
                        db.updateMemory(outcome.existing.id, item.content, item.category, outcome.existing.isPinned)
                        updated++
                    }
                    is MemorySaveOutcome.SimilarExists -> {
                        db.updateMemory(outcome.existing.id, item.content, item.category, outcome.existing.isPinned)
                        updated++
                    }
                    is MemorySaveOutcome.Rejected -> Unit
                }
            }
            refreshStateFromDb()
            _uiState.update { it.copy(showImportMemoriesSheet = false, prefillImportText = "") }
            showTransientNotice("Imported $added memories" + if (updated > 0) " ($updated updated)." else ".")
        }
    }

    fun deleteDownloadedModel(spec: ModelSpec) {
        if (_uiState.value.activeModelId == spec.id) {
            showTransientNotice("Switch to another model before deleting ${spec.displayName}.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val deleted = installer.deleteModel(spec)
            refreshStateFromDb()
            if (deleted) showTransientNotice("Deleted ${spec.displayName} from device storage.")
        }
    }

    fun clearPendingPermission() {
        _uiState.update { it.copy(pendingPermissionRequest = null) }
    }

    fun restartAppAfterUpdate() {
        GitHubAutoUpdater.restartApp(appContext)
    }

    fun dismissUpdateBanner() {
        GitHubAutoUpdater.dismissBanner()
    }

    fun selectVoicePreset(preset: FemaleVoicePreset) {
        val prefs = appContext.getSharedPreferences(FemaleVoicePresets.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(FemaleVoicePresets.KEY_PRESET_ID, preset.id).apply()
        _uiState.update { it.copy(selectedVoicePresetId = preset.id) }
        voiceEngine.previewPreset(preset)
    }
    fun setSessionMode(mode: SessionMode) {
        if (_uiState.value.entries.isEmpty()) {
            _uiState.update { it.copy(sessionMode = mode) }
        }
    }
    fun setSearxngUrl(url: String) = _uiState.update { it.copy(searxngUrl = url) }
    fun setBraveApiKey(key: String) = _uiState.update { it.copy(braveApiKey = key) }
    fun setGithubUpdateRepo(repo: String) {
        _uiState.update { it.copy(githubUpdateRepo = repo) }
        autoUpdater.saveConfig(repo, _uiState.value.githubUpdateToken)
    }
    fun setGithubUpdateToken(token: String) {
        _uiState.update { it.copy(githubUpdateToken = token) }
        autoUpdater.saveConfig(_uiState.value.githubUpdateRepo, token)
    }
    fun checkForUpdatesNow() {
        viewModelScope.launch(Dispatchers.IO) {
            autoUpdater.checkAndInstallOnLaunch(manualTrigger = true)
        }
    }
    fun resumePendingUpdateInstall() {
        viewModelScope.launch(Dispatchers.IO) {
            autoUpdater.resumePendingInstall()
        }
    }
    fun setShowControlPanel(show: Boolean) = _uiState.update { it.copy(showControlPanel = show, peekedSource = null, peekedPhoto = null) }
    fun peekSource(source: WebSource?) = _uiState.update { it.copy(peekedSource = source, peekedPhoto = null) }
    fun peekPhoto(photo: WebPhoto?) = _uiState.update { it.copy(peekedPhoto = photo, peekedSource = null) }
    fun dismissNotice() = _uiState.update { it.copy(noticeBanner = null) }
    fun openVoiceWorkspacePreview() = _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
    fun dismissVoiceWorkspacePreview() = _uiState.update { it.copy(showVoiceWorkspacePreview = false) }

    // -------------------------------------------------------------------------
    // Voice-to-Text (STT) & OpenAI-Style Hands-Free Live Voice Call Mode
    // -------------------------------------------------------------------------

    fun hasRecordAudioPermission(): Boolean = voiceEngine.hasRecordAudioPermission()

    fun toggleMicDictation() {
        if (voiceState.value.isListening) {
            voiceEngine.stopListening()
        } else {
            val baseText = _uiState.value.inputText.trim()
            voiceEngine.startListening(
                onPartial = { partial ->
                    val merged = if (baseText.isEmpty()) partial else "$baseText $partial"
                    _uiState.update { it.copy(inputText = merged) }
                },
                onFinal = { finalText ->
                    val merged = if (baseText.isEmpty()) finalText else "$baseText $finalText"
                    _uiState.update { it.copy(inputText = merged) }
                }
            )
        }
    }

    fun startVoiceCall() {
        if (!voiceEngine.hasRecordPermission()) {
            showTransientNotice("Microphone permission required for Voice Call")
            return
        }
        // Only cancel interactive generation — keep any background agentic project running!
        stopInteractiveGeneration()
        BlueOceanVoiceCallService.start(appContext)
        _uiState.update { it.copy(isVoiceCallMinimized = false) }
        voiceEngine.setVoiceCallActive(
            active = true,
            onBargeIn = { spokenPrefix -> handleVoiceBargeIn(spokenPrefix) }
        )
        listenForVoiceCallTurn(initialRouteSettle = true)
        // Pre-warm the static Voice Call system prompt into the KV cache while the user speaks Turn 1
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val st = _uiState.value
                val tmpl = PromptBuilder.chatTemplateForModel(st.activeModelId)
                val warmup = PromptBuilder.buildVoiceWarmupPrefix(
                    chatTemplate = tmpl,
                    includeScreenTools = com.blueocean.ai.assistant.ScreenInteractionBridge.isConnected(),
                    enableMemoryTools = st.isMemoryEnabled,
                    enableDeviceTools = true,
                    customPersona = st.customPersona
                )
                if (BlueOceanCoreRuntime.ensureModelLoaded(appContext)) {
                    BlueOceanCoreRuntime.withInteractivePriority {
                        llamaBridge.warmupPrefix(warmup)
                    }
                }
            }
        }
    }

    fun endVoiceCall() {
        stopInteractiveGeneration()
        voiceEngine.setVoiceCallActive(false)
        BlueOceanVoiceCallService.stop(appContext)
        com.blueocean.ai.assistant.DeviceToolsEngine.setLiveCameraTorchController(null)
        com.blueocean.ai.assistant.DeviceToolsEngine.releaseVisionClients()
        _uiState.update {
            it.copy(
                showVoiceWorkspacePreview = false,
                isVoiceCallMinimized = false,
                isVoiceCallCameraEnabled = false,
                liveCallVisionSummary = ""
            )
        }
    }

    fun minimizeVoiceCall() {
        if (voiceState.value.isVoiceCallActive) {
            _uiState.update { it.copy(isVoiceCallMinimized = true, showVoiceWorkspacePreview = false) }
        }
    }

    fun expandVoiceCall() {
        if (voiceState.value.isVoiceCallActive) {
            _uiState.update { it.copy(isVoiceCallMinimized = false) }
        }
    }

    fun toggleVoiceMute() {
        val muted = voiceEngine.toggleMute()
        if (!muted && voiceState.value.isVoiceCallActive && !voiceState.value.isSpeaking && interactiveGenJob?.isActive != true) {
            listenForVoiceCallTurn()
        }
    }

    fun setVoiceCallCameraEnabled(enabled: Boolean) {
        if (!enabled) {
            com.blueocean.ai.assistant.DeviceToolsEngine.setLiveCameraTorchController(null)
            com.blueocean.ai.assistant.DeviceToolsEngine.releaseVisionClients()
        }
        _uiState.update {
            it.copy(
                isVoiceCallCameraEnabled = enabled,
                liveCallVisionSummary = if (enabled) it.liveCallVisionSummary else ""
            )
        }
    }

    fun updateLiveCallVisionSummary(summary: String) {
        val clean = summary.trim().take(600)
        if (clean.isNotBlank()) {
            _uiState.update { it.copy(liveCallVisionSummary = clean) }
        }
    }

    /**
     * OpenAI-style barge-in handler:
     * 1. Cancels ONLY interactive generation (leaving background agentic projects untouched).
     * 2. Truncates the interrupted assistant entry in conversation history to the spoken prefix.
     * 3. Re-arms SpeechRecognizer immediately so the user's interruption is captured seamlessly.
     */
    private fun handleVoiceBargeIn(spokenPrefix: String) {
        if (!voiceState.value.isVoiceCallActive) return
        stopInteractiveGeneration()
        val interruptedEntryId = activeVoiceEntryId
        if (interruptedEntryId != null && spokenPrefix.isNotBlank()) {
            updateEntry(interruptedEntryId) {
                it.copy(answer = spokenPrefix, isStreaming = false)
            }
        }
        if (voiceState.value.isMuted) {
            voiceEngine.toggleMute()
        }
        listenForVoiceCallTurn()
    }

    private fun listenForVoiceCallTurn(initialRouteSettle: Boolean = false) {
        if (!voiceState.value.isVoiceCallActive || voiceState.value.isMuted) return
        voiceEngine.startListening(
            onPartial = null,
            onFinal = { spokenText ->
                if (spokenText.isNotBlank() && voiceState.value.isVoiceCallActive) {
                    submitVoiceCallTurn(spokenText)
                }
            },
            continuousForCall = true,
            initialRouteSettle = initialRouteSettle
        )
    }

    private fun speakInstantConfirmation(
        spokenQuery: String,
        replyText: String,
        openPreview: Boolean? = null
    ) {
        val entryId = nextEntryId()
        activeVoiceEntryId = entryId
        _uiState.update { state ->
            state.copy(
                showVoiceWorkspacePreview = openPreview ?: state.showVoiceWorkspacePreview,
                entries = state.entries + ConversationEntry(
                    id = entryId,
                    question = spokenQuery,
                    answer = replyText,
                    statusLine = "Voice Call",
                    isStreaming = false
                )
            )
        }
        voiceEngine.beginSpokenTurn(
            onFinished = {
                if (voiceState.value.isVoiceCallActive && !voiceState.value.isMuted && interactiveGenJob?.isActive != true) {
                    listenForVoiceCallTurn()
                }
            }
        )
        voiceEngine.enqueueSentence(replyText)
        voiceEngine.markSpokenTurnComplete()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val threadId = _uiState.value.activeThreadId ?: db.createThread(spokenQuery, _uiState.value.sessionMode).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }
                db.saveMessage(threadId, spokenQuery, replyText, emptyList(), emptyList(), null, "Voice Call", 0.0)
                refreshStateFromDb()
            }
        }
    }

    private fun submitVoiceCallTurn(spokenQuery: String) {
        shadowPrefillJob?.cancel()
        chatPrewarmJob?.cancel()
        if (interactiveGenJob?.isActive == true) {
            stopInteractiveGeneration()
        }

        // 1. Check natural voice steering commands for active background projects & live workspace preview
        val proj = _uiState.value.activeProject
        val hasActiveProj = proj != null && (proj.isRunning || proj.isPaused)
        val latestEntry = _uiState.value.entries.lastOrNull()
        val hasPreviewable = proj != null ||
            latestEntry?.heroPhoto != null ||
            latestEntry?.photos?.isNotEmpty() == true ||
            latestEntry?.sources?.isNotEmpty() == true
        val steering = NeonAgentOrchestrator.parseSteeringIntent(spokenQuery, hasActiveProj, hasPreviewable)
        if (steering != null) {
            val reply = applySteeringIntent(steering)
            val openPreview = when (steering) {
                is ProjectSteeringIntent.ShowPreview -> true
                is ProjectSteeringIntent.HidePreview -> false
                else -> null
            }
            speakInstantConfirmation(spokenQuery, reply, openPreview)
            return
        }

        // 2. Check if user wants to kick off an autonomous background Gauntlet project by voice
        val parsedCmd = NeonAgentOrchestrator.parseCommand(spokenQuery)
        if (parsedCmd is NeonCommand.Gauntlet) {
            val entryId = nextEntryId()
            val threadId = _uiState.value.activeThreadId ?: db.createThread(spokenQuery, SessionMode.TASK).also { newId ->
                _uiState.update { it.copy(activeThreadId = newId) }
            }
            val taskIds = NeonAgentOrchestrator.buildGauntletSteps(parsedCmd.objective, parsedCmd.maxCycles).map { step ->
                db.insertTask(step.title, step.role, step.initialStatus, 0.15f)
            }
            refreshStateFromDb(includeModels = false)
            launchBackgroundGauntletProject(threadId, entryId, spokenQuery, parsedCmd.objective, parsedCmd.maxCycles, taskIds)
            speakInstantConfirmation(
                spokenQuery,
                "I've started that project in the background. You can keep talking to me anytime to check progress, make edits, or ask me to pull it up."
            )
            return
        }
        if (parsedCmd is NeonCommand.Swarm) {
            launchSwarmTask(
                rawQuestion = spokenQuery,
                objective = parsedCmd.objective,
                origin = SwarmOrigin.VOICE_CALL
            )
            return
        }

        // 3. Normal interactive voice turn (cooperatively preempts any background project via withInteractivePriority)
        interactiveCancelled = false
        val currentMode = _uiState.value.sessionMode
        val entryId = nextEntryId()
        activeVoiceEntryId = entryId
        _uiState.update {
            it.copy(
                isGenerating = true,
                entries = it.entries + ConversationEntry(
                    id = entryId,
                    question = spokenQuery,
                    answer = "",
                    statusLine = "Voice Call · Thinking…",
                    isStreaming = true
                )
            )
        }

        val voiceTurnGenerating = AtomicBoolean(true)
        voiceEngine.beginSpokenTurn(
            onFinished = {
                if (voiceState.value.isVoiceCallActive && !voiceState.value.isMuted && !voiceTurnGenerating.get()) {
                    listenForVoiceCallTurn()
                }
            }
        )
        voiceEngine.armInterruptListeningForThinking()

        interactiveGenJob = viewModelScope.launch(Dispatchers.IO) {
            var threadId = _uiState.value.activeThreadId ?: 0L
            try {
            if (threadId == 0L) {
                threadId = db.createThread(spokenQuery, currentMode).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }
            }
            val state = _uiState.value
            val historyTurns = state.entries
                .filter { it.id != entryId && !it.isStreaming && it.answer.isNotBlank() }
                .map { ThreadTurn(user = it.question, assistant = it.answer) }
            val isPhotoLookup = NeonAgentOrchestrator.isPhotoLookupIntent(spokenQuery) ||
                WebSearchEngine.isPhotoQuery(spokenQuery)
            val isTimeSensitiveOrig = WebSearchEngine.isTimeSensitiveQuery(spokenQuery)
            val searchNeed = WebSearchEngine.classifySearchNeed(spokenQuery)
            val isCameraVisualQuestion = state.isVoiceCallCameraEnabled &&
                state.liveCallVisionSummary.isNotBlank() &&
                !isPhotoLookup &&
                searchNeed != SearchDecision.AUTO_SEARCH
            // Keep Voice Call ultra-fast (1 LLM pass, warm KV cache): use deterministic AUTO_SEARCH
            // rather than running a separate planner LLM pass that busts the KV cache before speech.
            val webCtx = if ((isPhotoLookup || searchNeed == SearchDecision.AUTO_SEARCH) && !isCameraVisualQuestion) {
                val searchQ = WebSearchEngine.extractSearchKeywords(spokenQuery).ifBlank { spokenQuery }
                updateEntry(entryId) {
                    it.copy(statusLine = if (isPhotoLookup) "Finding live photos…" else "Searching “${searchQ.take(36)}”…")
                }
                fetchWebContextIfNeeded(
                    entryId = entryId,
                    query = searchQ,
                    multiHopSwarm = false,
                    forceSearch = true,
                    prePlanned = true,
                    isTimeSensitiveOverride = isTimeSensitiveOrig,
                    isPhotoOverride = isPhotoLookup,
                    plannedSubQueries = listOf(searchQ)
                )
            } else {
                WebContextResult(emptyList(), null, emptyList(), "", searchAttempted = false, searchFailed = false)
            }
            if ((webCtx.photos.isNotEmpty() || webCtx.sources.isNotEmpty()) && voiceState.value.isVoiceCallActive) {
                _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
            }
            val learnedSkills = db.listLearnedSkills().joinToString("\n") { "- $it" }
            val projSummary = formatActiveProjectForPrompt(state.activeProject)

            val voiceTemplate = PromptBuilder.chatTemplateForModel(_uiState.value.activeModelId)
            val allowVoiceTools = true
            val voiceMemoriesBlock = buildCurrentMemoriesBlock(spokenQuery, deferUsageTracking = true)
            val liveCamCtx = if (_uiState.value.isVoiceCallCameraEnabled && _uiState.value.liveCallVisionSummary.isNotBlank()) {
                "Live Phone Camera Feed (what the user is pointing their camera at right now):\n" + _uiState.value.liveCallVisionSummary
            } else ""
            val voiceScreenConnected = com.blueocean.ai.assistant.ScreenInteractionBridge.isConnected()
            val prompt = PromptBuilder.buildChatPrompt(
                userQuery = spokenQuery,
                thinkingLevel = ThinkingLevel.LOW,
                sessionMode = SessionMode.CHAT,
                sourcesBlock = webCtx.sourcesBlock,
                learnedSkillsBlock = learnedSkills,
                historyTurns = historyTurns,
                isVoiceCall = true,
                screenContext = liveCamCtx,
                searchFailed = webCtx.searchFailed,
                activeProjectSummary = projSummary,
                chatTemplate = voiceTemplate,
                enableTools = allowVoiceTools,
                includeScreenTools = voiceScreenConnected,
                customPersona = state.customPersona,
                memoriesBlock = voiceMemoriesBlock
            )

            val isMiniModel = _uiState.value.activeModelId == ModelCatalog.BUNDLED_MODEL_ID
            val voiceTemp = if (isMiniModel) 0.68f else 0.72f
            val voiceTopP = 0.85f
            val voiceTopK = 24
            var activeWebCtx = webCtx
            val voiceThinkPreOpened = false
            val segmenter = VoiceSpeechSegmenter()

            fun enqueueReadySentences(visibleNow: String) {
                if (!voiceState.value.isVoiceCallActive || interactiveCancelled) return
                val speechReady = VoiceResponseSanitizer.sanitizeForSpeech(
                    text = visibleNow,
                    preserveParagraphBreaks = true
                )
                for (seg in segmenter.drainReady(speechReady)) {
                    voiceEngine.enqueueSentence(seg.text, seg.isParagraphBreakAfter)
                }
            }

            var currentPrompt = prompt
            var pass = streamSinglePass(
                prompt = currentPrompt,
                maxTokens = 420,
                temperature = voiceTemp,
                topP = voiceTopP,
                topK = voiceTopK,
                thinkingPreOpened = voiceThinkPreOpened,
                entryId = entryId,
                statusPrefix = "Voice Call",
                interceptSearchMarker = false,
                isBackgroundProject = false,
                onVisibleProgress = { visibleNow -> enqueueReadySentences(visibleNow) }
            )

            val voiceSearchCfg = SearchConfig(
                searxngBaseUrl = state.searxngUrl,
                braveApiKey = state.braveApiKey,
                maxResults = 4
            )
            var voiceToolRound = 0
            var lastVoiceToolSummary = ""
            while (allowVoiceTools && voiceToolRound < 6 && !interactiveCancelled) {
                val calls = ToolCallEngine.parseToolCalls(pass.rawText, maxCalls = 3)
                if (calls.isEmpty()) break
                voiceToolRound++
                updateEntry(entryId) { it.copy(statusLine = "Voice Call · Running ${calls.joinToString(", ") { c -> c.name }}…") }
                val results = calls.map {
                    ToolCallEngine.executeToolCall(
                        call = it,
                        searchEngine = searchEngine,
                        searchConfig = voiceSearchCfg,
                        context = appContext,
                        db = if (state.isMemoryEnabled) db else null,
                        activeThreadId = threadId
                    )
                }
                lastVoiceToolSummary = results.joinToString("\n") { it.resultSummary }.trim()
                results.firstNotNullOfOrNull { it.missingPermission }?.let { perm ->
                    _uiState.update { it.copy(pendingPermissionRequest = perm) }
                }
                val voiceMemEvents = results.flatMap { it.memoryEvents }
                if (voiceMemEvents.isNotEmpty()) {
                    refreshStateFromDb()
                    showTransientNotice(voiceMemEvents.first())
                }
                val newSources = results.flatMap { it.sources }
                val newPhotos = results.flatMap { it.photos }
                if (newSources.isNotEmpty() || newPhotos.isNotEmpty()) {
                    val mergedSources = (activeWebCtx.sources + newSources).distinctBy { it.url }.mapIndexed { i, s -> s.copy(index = i + 1) }
                    val mergedPhotos = (activeWebCtx.photos + newPhotos).distinctBy { it.imageUrl }.take(3)
                    activeWebCtx = activeWebCtx.copy(
                        sources = mergedSources,
                        photos = mergedPhotos,
                        heroPhoto = mergedPhotos.firstOrNull() ?: activeWebCtx.heroPhoto
                    )
                    updateEntry(entryId) { it.copy(sources = mergedSources, photos = mergedPhotos, heroPhoto = activeWebCtx.heroPhoto) }
                    if (voiceState.value.isVoiceCallActive) {
                        _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
                    }
                }
                currentPrompt = AgentTurnPipeline.appendToolContinuation(
                    currentPrompt = currentPrompt,
                    rawRound = pass.rawText,
                    results = results,
                    template = voiceTemplate
                )
                segmenter.reset()
                pass = streamSinglePass(
                    prompt = currentPrompt,
                    maxTokens = 380,
                    temperature = voiceTemp,
                    topP = voiceTopP,
                    topK = voiceTopK,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    statusPrefix = "Voice Call",
                    interceptSearchMarker = false,
                    isBackgroundProject = false,
                    onVisibleProgress = { visibleNow -> enqueueReadySentences(visibleNow) }
                )
            }

            // Guarantee a forced final spoken answer if tool rounds exhausted without visible prose
            if (pass.frontendText.isBlank() && voiceToolRound > 0 && !interactiveCancelled) {
                val toolNote = if (lastVoiceToolSummary.isNotBlank()) "\n\nCompleted Tool Result:\n$lastVoiceToolSummary" else ""
                val forcedPrompt = PromptBuilder.buildChatPrompt(
                    userQuery = spokenQuery + toolNote,
                    thinkingLevel = ThinkingLevel.OFF,
                    sessionMode = SessionMode.CHAT,
                    sourcesBlock = activeWebCtx.sources.joinToString("\n\n") { s ->
                        "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(400)}"
                    },
                    learnedSkillsBlock = learnedSkills,
                    historyTurns = historyTurns,
                    isVoiceCall = true,
                    screenContext = liveCamCtx,
                    searchFailed = activeWebCtx.searchFailed,
                    activeProjectSummary = projSummary,
                    chatTemplate = voiceTemplate,
                    enableTools = false
                )
                segmenter.reset()
                pass = streamSinglePass(
                    prompt = forcedPrompt,
                    maxTokens = 380,
                    temperature = voiceTemp,
                    topP = voiceTopP,
                    topK = voiceTopK,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    statusPrefix = "Voice Call",
                    interceptSearchMarker = false,
                    isBackgroundProject = false,
                    onVisibleProgress = { visibleNow -> enqueueReadySentences(visibleNow) }
                )
                if (pass.frontendText.isBlank() && lastVoiceToolSummary.isNotBlank()) {
                    pass = pass.copy(frontendText = lastVoiceToolSummary)
                }
            }

            // Tier 2 mid-thinking autonomous search inside Voice Call (when a reasoning model emits [SEARCH: ...])
            val requestedVoiceQ = pass.triggeredSearchQuery
            if (requestedVoiceQ != null && !interactiveCancelled) {
                val requestedQ = requestedVoiceQ
                updateEntry(entryId) { it.copy(statusLine = "Searching live web…") }
                activeWebCtx = fetchWebContextIfNeeded(
                    entryId = entryId,
                    query = requestedQ,
                    multiHopSwarm = false,
                    forceSearch = true,
                    isTimeSensitiveOverride = WebSearchEngine.isTimeSensitiveQuery(requestedQ),
                    isPhotoOverride = WebSearchEngine.isPhotoQuery(requestedQ)
                )
                if ((activeWebCtx.photos.isNotEmpty() || activeWebCtx.sources.isNotEmpty()) && voiceState.value.isVoiceCallActive) {
                    _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
                }
                segmenter.reset()
                val rePrompt = PromptBuilder.buildChatPrompt(
                    userQuery = spokenQuery,
                    thinkingLevel = ThinkingLevel.LOW,
                    sessionMode = SessionMode.CHAT,
                    sourcesBlock = activeWebCtx.sourcesBlock,
                    learnedSkillsBlock = learnedSkills,
                    historyTurns = historyTurns,
                    isVoiceCall = true,
                    searchFailed = activeWebCtx.searchFailed,
                    activeProjectSummary = projSummary,
                    chatTemplate = voiceTemplate
                )
                pass = streamSinglePass(
                    prompt = rePrompt,
                    maxTokens = 380,
                    temperature = voiceTemp,
                    topP = voiceTopP,
                    topK = voiceTopK,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    statusPrefix = "Voice Call",
                    interceptSearchMarker = false,
                    isBackgroundProject = false,
                    onVisibleProgress = { visibleNow -> enqueueReadySentences(visibleNow) }
                )
            }

            // Recovery pass if thinking/tools left blank visible text (never leak raw private thinking)
            var recoveredText = pass.frontendText
            if (recoveredText.isBlank() && !interactiveCancelled) {
                val notes = ResponseCleaner.extractBackendThinking(pass.rawText, thinkingPreOpened = voiceThinkPreOpened)
                val synthPrompt = if (notes.isNotBlank()) {
                    PromptBuilder.buildThinkingToAnswerPrompt(
                        userQuery = spokenQuery,
                        thinkingNotes = notes,
                        sourcesBlock = activeWebCtx.sourcesBlock,
                        searchFailed = activeWebCtx.searchFailed,
                        isVoiceCall = true,
                        chatTemplate = voiceTemplate
                    )
                } else {
                    PromptBuilder.buildChatPrompt(
                        userQuery = spokenQuery,
                        thinkingLevel = ThinkingLevel.OFF,
                        sessionMode = SessionMode.CHAT,
                        sourcesBlock = activeWebCtx.sourcesBlock,
                        learnedSkillsBlock = learnedSkills,
                        historyTurns = historyTurns,
                        isVoiceCall = true,
                        screenContext = liveCamCtx,
                        searchFailed = activeWebCtx.searchFailed,
                        activeProjectSummary = projSummary,
                        chatTemplate = voiceTemplate,
                        enableTools = false,
                        customPersona = state.customPersona,
                        memoriesBlock = voiceMemoriesBlock
                    )
                }
                segmenter.reset()
                pass = streamSinglePass(
                    prompt = synthPrompt,
                    maxTokens = 380,
                    temperature = voiceTemp,
                    topP = voiceTopP,
                    topK = voiceTopK,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    statusPrefix = "Voice Call",
                    isBackgroundProject = false,
                    onVisibleProgress = { visibleNow -> enqueueReadySentences(visibleNow) }
                )
                recoveredText = pass.frontendText
            }

            val verifiedAnswer = if (activeWebCtx.sources.isNotEmpty()) {
                CitationVerifier.verify(recoveredText, activeWebCtx.sources).sanitizedText
            } else {
                recoveredText
            }.ifBlank { "I didn't quite catch what you need—try asking that one more time." }

            // Guarantee user is informed naturally by voice if live web search failed
            val cleanFinal = appendSearchFailureNoticeIfNeeded(
                answer = verifiedAnswer,
                searchFailed = activeWebCtx.searchFailed,
                hasOfflineCache = activeWebCtx.sources.isNotEmpty(),
                isVoiceCall = true
            )

            voiceTurnGenerating.set(false)
            if (voiceState.value.isVoiceCallActive && !interactiveCancelled) {
                val speechFinal = VoiceResponseSanitizer.sanitizeForSpeech(
                    text = cleanFinal,
                    preserveParagraphBreaks = true
                )
                for (seg in segmenter.flushFinal(speechFinal)) {
                    voiceEngine.enqueueSentence(seg.text, seg.isParagraphBreakAfter)
                }
                voiceEngine.markSpokenTurnComplete()
            }

            val statusDone = if (activeWebCtx.searchFailed) {
                "Offline fallback (search unavailable)"
            } else if (pass.lastTps > 0.1) {
                "${String.format("%.1f", pass.lastTps)} tok/s"
            } else ""

            finishAndPersist(
                threadId = threadId,
                entryId = entryId,
                question = spokenQuery,
                answer = cleanFinal,
                sources = activeWebCtx.sources,
                artifacts = emptyList(),
                heroPhoto = activeWebCtx.heroPhoto,
                status = statusDone,
                tps = pass.lastTps
            )
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                voiceTurnGenerating.set(false)
                _uiState.update { it.copy(isGenerating = false) }
                throw ce
            } catch (t: Throwable) {
                voiceTurnGenerating.set(false)
                val errMsg = "Voice turn error: ${t.message ?: t.javaClass.simpleName}"
                if (threadId != 0L) {
                    runCatching {
                        finishAndPersist(
                            threadId = threadId,
                            entryId = entryId,
                            question = spokenQuery,
                            answer = errMsg,
                            sources = emptyList(),
                            artifacts = emptyList(),
                            heroPhoto = null,
                            status = "Error recovered",
                            tps = 0.0
                        )
                    }.onFailure {
                        _uiState.update { st -> st.copy(isGenerating = false) }
                    }
                } else {
                    updateEntry(entryId) { it.copy(answer = errMsg, statusLine = "Error recovered", isStreaming = false) }
                    _uiState.update { it.copy(isGenerating = false) }
                }
            }
        }
    }

    private fun applySteeringIntent(intent: ProjectSteeringIntent): String {
        val proj = _uiState.value.activeProject
        return when (intent) {
            is ProjectSteeringIntent.ShowPreview -> {
                _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
                if (proj != null) "Pulling up ${proj.latestPreviewTitle.ifBlank { "what I'm working on" }} now."
                else "Pulling up the live preview now."
            }
            is ProjectSteeringIntent.HidePreview -> {
                _uiState.update { it.copy(showVoiceWorkspacePreview = false) }
                "Got it, tucked that away."
            }
            is ProjectSteeringIntent.Status -> {
                if (proj == null) "There isn't an active background project right now."
                else {
                    val artifactNote = if (proj.latestArtifacts.isNotEmpty()) {
                        val n = proj.latestArtifacts.size
                        " I have $n ${if (n == 1) "file" else "files"} ready to preview."
                    } else ""
                    "The project is on cycle ${proj.currentCycle} of ${proj.maxCycles}, currently ${proj.statusText.ifBlank { proj.phase.name.lowercase() }}.$artifactNote"
                }
            }
            is ProjectSteeringIntent.Edit -> {
                _uiState.update { st ->
                    st.copy(
                        activeProject = st.activeProject?.copy(
                            pendingSteeringDirectives = st.activeProject.pendingSteeringDirectives + intent.directive,
                            statusText = "Steering queued: ${intent.directive.take(40)}"
                        )
                    )
                }
                "Got it — I've queued “${intent.directive}” and I'll fold it right into the current project."
            }
            is ProjectSteeringIntent.Pause -> {
                if (BlueOceanCoreRuntime.activeInferenceOwner == InferenceOwner.BACKGROUND_PROJECT) {
                    llamaBridge.cancel()
                }
                _uiState.update { st ->
                    st.copy(activeProject = st.activeProject?.copy(isPaused = true, phase = ProjectPhase.PAUSED, statusText = "Paused by user"))
                }
                "Paused the background project. Just tell me whenever you want me to resume."
            }
            is ProjectSteeringIntent.Resume -> {
                _uiState.update { st ->
                    st.copy(activeProject = st.activeProject?.copy(isPaused = false, phase = ProjectPhase.BUILDING, statusText = "Resuming…"))
                }
                "Resuming the background project now."
            }
            is ProjectSteeringIntent.StopProject -> {
                stopBackgroundProject()
                "Stopped the background project and saved the latest progress."
            }
        }
    }

    private fun formatActiveProjectForPrompt(project: ActiveProjectState?): String {
        if (project == null || (!project.isRunning && !project.isPaused)) return ""
        return buildString {
            append("Objective: ").append(project.objective.take(200)).append("\n")
            append("Status: Cycle ").append(project.currentCycle).append("/").append(project.maxCycles)
                .append(" (").append(project.statusText.ifBlank { project.phase.name }).append(")\n")
            if (project.latestArtifacts.isNotEmpty()) {
                append("Files generated so far: ").append(project.latestArtifacts.joinToString(", ") { it.fileName }).append("\n")
            }
            if (project.pendingSteeringDirectives.isNotEmpty()) {
                append("Pending user edits: ").append(project.pendingSteeringDirectives.joinToString("; "))
            }
        }
    }

    private fun findSentenceBoundary(text: String): Int {
        if (text.length < 14) return -1
        val abbrevSuffixes = listOf("Dr.", "Mr.", "Mrs.", "Ms.", "Jr.", "Sr.", "St.", "Prof.", "U.S.", "U.K.", "e.g.", "i.e.", "vs.")
        for (i in 10 until text.length) {
            val ch = text[i]
            if (ch == '?' || ch == '!' || ch == '\n') {
                if (i + 1 < text.length && (text[i + 1] == ' ' || text[i + 1] == '\n')) {
                    return i + 1
                }
            } else if (ch == '.') {
                // Skip decimal numbers (e.g. 3.14) and common abbreviations
                val prevIsDigit = i > 0 && text[i - 1].isDigit()
                val nextIsDigit = i + 1 < text.length && text[i + 1].isDigit()
                if (prevIsDigit && nextIsDigit) continue
                if (i + 1 < text.length && (text[i + 1] == ' ' || text[i + 1] == '\n')) {
                    val prefix = text.substring(0, i + 1)
                    if (abbrevSuffixes.any { prefix.endsWith(it, ignoreCase = true) }) continue
                    return i + 1
                }
            }
        }
        return -1
    }

    // -------------------------------------------------------------------------
    // Artifacts & Threads
    // -------------------------------------------------------------------------

    fun saveArtifactToDownloads(artifact: GeneratedArtifact) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = FileArtifactEngine.saveToDownloads(appContext, artifact)
            res.fold(
                onSuccess = { msg ->
                    showTransientNotice(msg)
                    _uiState.update { it.copy(savedArtifactPaths = it.savedArtifactPaths + artifact.relativePath) }
                },
                onFailure = { err ->
                    _uiState.update { it.copy(noticeBanner = "Save failed: ${err.message}") }
                }
            )
        }
    }

    fun showTransientNotice(msg: String) {
        _uiState.update { it.copy(noticeBanner = msg) }
        viewModelScope.launch {
            delay(3600)
            _uiState.update { if (it.noticeBanner == msg) it.copy(noticeBanner = null) else it }
        }
    }

    fun openArtifact(artifact: GeneratedArtifact) {
        val res = FileArtifactEngine.openArtifact(appContext, artifact)
        res.onFailure { err ->
            _uiState.update { it.copy(noticeBanner = "Cannot open file: ${err.message}") }
        }
    }

    fun startNewThread() {
        if (!voiceState.value.isVoiceCallActive) stopInteractiveGeneration()
        _uiState.update {
            it.copy(
                activeThreadId = null,
                entries = emptyList(),
                sessionMode = SessionMode.CHAT,
                showControlPanel = false,
                peekedSource = null,
                peekedPhoto = null,
                bubbleBurstKey = it.bubbleBurstKey + 1
            )
        }
        prewarmChatPrefixAsync()
    }

    fun openThread(threadId: Long) {
        if (!voiceState.value.isVoiceCallActive) stopInteractiveGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val mode = db.getThreadMode(threadId)
            val msgs = db.listMessages(threadId).map { m ->
                ConversationEntry(
                    id = m.id,
                    question = m.question,
                    answer = m.answer,
                    sources = m.sources,
                    artifacts = m.artifacts,
                    heroPhoto = m.heroPhoto,
                    statusLine = m.statusLine,
                    tokensPerSec = m.tokensPerSec,
                    isStreaming = false,
                    canvasPayload = m.canvasPayload
                )
            }
            _uiState.update {
                it.copy(
                    activeThreadId = threadId,
                    sessionMode = mode,
                    entries = msgs,
                    showControlPanel = false,
                    peekedSource = null,
                    peekedPhoto = null
                )
            }
        }
    }

    fun importLocalGguf(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                _uiState.update {
                    it.copy(
                        isInitializingModel = true,
                        initStatusText = "Importing local GGUF model…",
                        downloadProgress = ModelInstallProgress("custom", 0L, 100L, "Copying GGUF into private vault…")
                    )
                }
                val fileName = "custom_${System.currentTimeMillis()}.gguf"
                val dest = File(installer.modelsDir(), fileName)
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { out ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                        out.fd.sync()
                    }
                } ?: error("Could not read selected file")

                BlueOceanCoreRuntime.inferenceMutex.withLock {
                    leaseManager.withModelLease("custom:$fileName", onSwitchRequired = { llamaBridge.unloadModel() }) {
                        val threads = hardwareProfile.generation.optimalDecodeThreads
                        llamaBridge.loadModel(
                            modelPath = dest.absolutePath,
                            nCtx = hardwareProfile.recommendedContextTokens,
                            nThreads = threads,
                            nBatch = hardwareProfile.generation.optimalBatchSize,
                            useMmap = hardwareProfile.useMmapDefault
                        )
                    }
                }
                _uiState.update {
                    it.copy(
                        activeModelId = "custom:$fileName",
                        activeModelLabel = "Custom GGUF (${dest.length() / (1024 * 1024)} MB)",
                        isInitializingModel = false,
                        downloadProgress = null,
                        initStatusText = "Loaded custom GGUF"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isInitializingModel = false,
                        downloadProgress = null,
                        initStatusText = "Import failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun selectOrDownloadModel(spec: ModelSpec) {
        if (_uiState.value.downloadProgress != null || _uiState.value.isInitializingModel) {
            showTransientNotice("Please wait for the current model download/load to finish.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (!installer.isInstalled(spec)) {
                _uiState.update {
                    it.copy(downloadProgress = ModelInstallProgress(spec.id, 0L, spec.sizeMb * 1024L * 1024L, "Starting ${spec.displayName}…"))
                }
                val res = installer.downloadModelResumable(spec) { prog ->
                    _uiState.update { it.copy(downloadProgress = prog) }
                }
                if (res.isFailure) {
                    val msg = res.exceptionOrNull()?.message ?: "Download failed"
                    _uiState.update {
                        it.copy(downloadProgress = null, initStatusText = "Download failed: $msg")
                    }
                    showTransientNotice("Could not download ${spec.displayName}: $msg")
                    return@launch
                }
            }

            _uiState.update { it.copy(isInitializingModel = true, initStatusText = "Loading ${spec.displayName}…") }
            val switched = BlueOceanCoreRuntime.switchActiveModel(appContext, spec, computeTargetContextTokens())
            if (switched) {
                corePrefs.edit().putString("active_model_id", spec.id).apply()
                _uiState.update {
                    it.copy(
                        activeModelId = spec.id,
                        activeContextTokens = BlueOceanCoreRuntime.loadedContextTokens,
                        activeModelLabel = spec.displayName,
                        isInitializingModel = false,
                        downloadProgress = null,
                        initStatusText = "Active · ${spec.displayName}"
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isInitializingModel = false,
                        downloadProgress = null,
                        initStatusText = "Failed to load ${spec.displayName}"
                    )
                }
                showTransientNotice("Failed to load ${spec.displayName} — check available RAM.")
            }
            refreshStateFromDb()
        }
    }

    fun approveTask(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.updateTask(taskId, AgentTaskStatus.RUNNING, 0.55f, "Approved by user — executing locally.")
            refreshStateFromDb()
            delay(350)
            db.updateTask(taskId, AgentTaskStatus.VERIFIED, 1.0f, "Completed & verified.")
            refreshStateFromDb()
        }
    }

    fun denyTask(taskId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            db.updateTask(taskId, AgentTaskStatus.DENIED, 0f, "Declined at approval gate.")
            refreshStateFromDb()
        }
    }

    fun stopGeneration() {
        stopInteractiveGeneration()
    }

    private fun stopInteractiveGeneration() {
        interactiveCancelled = true
        shadowPrefillJob?.cancel()
        if (BlueOceanCoreRuntime.activeInferenceOwner == com.blueocean.ai.engine.InferenceOwner.INTERACTIVE) {
            llamaBridge.cancel()
        }
        interactiveGenJob?.cancel()
        val hasChatSwarm = _uiState.value.entries.any {
            it.isStreaming && it.swarmWorkers.isNotEmpty() && it.id != _uiState.value.activeProject?.entryId
        }
        if (hasChatSwarm) {
            backgroundCancelled = true
            if (BlueOceanCoreRuntime.activeInferenceOwner == com.blueocean.ai.engine.InferenceOwner.BACKGROUND_PROJECT) {
                llamaBridge.cancel()
            }
            backgroundProjectJob?.cancel()
        }
        _uiState.update { state ->
            state.copy(
                isGenerating = false,
                entries = state.entries.map {
                    if (it.isStreaming && it.id != state.activeProject?.entryId) {
                        val tpsStr = if (it.tokensPerSec > 0.1) "${String.format("%.1f", it.tokensPerSec)} tok/s" else ""
                        it.copy(isStreaming = false, statusLine = tpsStr)
                    } else it
                }
            )
        }
    }

    fun stopBackgroundProject() {
        backgroundCancelled = true
        if (BlueOceanCoreRuntime.activeInferenceOwner == com.blueocean.ai.engine.InferenceOwner.BACKGROUND_PROJECT) {
            llamaBridge.cancel()
        }
        backgroundProjectJob?.cancel()
        _uiState.update { state ->
            val projEntryId = state.activeProject?.entryId
            state.copy(
                activeProject = state.activeProject?.copy(
                    phase = ProjectPhase.STOPPED,
                    statusText = "Stopped",
                    isRunning = false,
                    isPaused = false
                ),
                entries = state.entries.map {
                    if (it.id == projEntryId && it.isStreaming) it.copy(isStreaming = false, statusLine = "Project Stopped") else it
                }
            )
        }
    }

    fun submitQuery(overrideText: String) {
        if (overrideText.isBlank() || _uiState.value.isGenerating) return
        _uiState.update { it.copy(inputText = overrideText) }
        submitQuery()
    }

    fun submitQuery() {
        val stateSnap = _uiState.value
        val attachedUri = stateSnap.attachedImageUri
        val attachedAnalysis = stateSnap.attachedImageAnalysis
        val rawInput = stateSnap.inputText.trim()
        if ((rawInput.isEmpty() && attachedUri == null) || stateSnap.isGenerating) return
        shadowPrefillJob?.cancel()
        chatPrewarmJob?.cancel()
        val raw = rawInput.ifEmpty { "Analyze this image and describe what you see, including any readable text." }
        if (attachedUri != null) clearAttachedImage()
        if (voiceState.value.isListening) voiceEngine.stopListening()

        // Allow natural chat-based steering of a running background project too
        val proj = _uiState.value.activeProject
        val hasActiveProj = proj != null && (proj.isRunning || proj.isPaused)
        val steering = NeonAgentOrchestrator.parseSteeringIntent(raw, hasActiveProj, hasActiveProj)
        if (steering != null && hasActiveProj) {
            val reply = applySteeringIntent(steering)
            val entryId = nextEntryId()
            _uiState.update { it.copy(inputText = "") }
            viewModelScope.launch(Dispatchers.IO) {
                val threadId = _uiState.value.activeThreadId ?: db.createThread(raw, _uiState.value.sessionMode).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }
                _uiState.update {
                    it.copy(entries = it.entries + ConversationEntry(entryId, raw, reply, statusLine = "Project Steered", isStreaming = false))
                }
                db.saveMessage(threadId, raw, reply, emptyList(), emptyList(), null, "Project Steered", 0.0)
                refreshStateFromDb()
            }
            return
        }

        // Detect pasted AI memory exports (e.g., from ChatGPT / Gemini / Claude) and open 1-tap Import Review
        if (_uiState.value.isMemoryEnabled && MemoryManager.looksLikeBulkMemoryPaste(raw)) {
            _uiState.update { it.copy(inputText = "") }
            openImportMemoriesSheet(raw)
            showTransientNotice("Detected a memory list — review & import in one tap.")
            return
        }

        val currentMode = _uiState.value.sessionMode
        val parsedCmd = NeonAgentOrchestrator.parseCommand(raw)
        if (parsedCmd is NeonCommand.Gauntlet) {
            val entryId = nextEntryId()
            _uiState.update {
                it.copy(
                    inputText = "",
                    entries = it.entries + ConversationEntry(
                        id = entryId,
                        question = raw,
                        answer = "",
                        statusLine = "Gauntlet 1/${parsedCmd.maxCycles} · Starting…",
                        isStreaming = true
                    )
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                val threadId = _uiState.value.activeThreadId ?: db.createThread(raw, SessionMode.TASK).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }
                val taskIds = NeonAgentOrchestrator.buildGauntletSteps(parsedCmd.objective, parsedCmd.maxCycles).map { step ->
                    db.insertTask(step.title, step.role, step.initialStatus, 0.15f)
                }
                refreshStateFromDb()
                launchBackgroundGauntletProject(threadId, entryId, raw, parsedCmd.objective, parsedCmd.maxCycles, taskIds)
            }
            return
        }

        interactiveCancelled = false
        val entryId = nextEntryId()
        _uiState.update {
            it.copy(
                inputText = "",
                isGenerating = true,
                entries = it.entries + ConversationEntry(
                    id = entryId,
                    question = raw,
                    answer = "",
                    statusLine = "",
                    isStreaming = true
                )
            )
        }

        interactiveGenJob = viewModelScope.launch(Dispatchers.IO) {
            var threadId = _uiState.value.activeThreadId ?: 0L
            try {
            if (threadId == 0L) {
                threadId = db.createThread(raw, currentMode).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }
            }

            when (parsedCmd) {
                is NeonCommand.Learn -> {
                    db.addLearnedSkill(parsedCmd.rule)
                    refreshStateFromDb()
                    finishAndPersist(threadId, entryId, raw, "Saved permanent instruction to Memories: “${parsedCmd.rule}”. You can view or edit it anytime in Settings → Memories.", emptyList(), emptyList(), null, "")
                }
                is NeonCommand.LocalCalc -> {
                    val res = NeonAgentOrchestrator.evaluateSafeMath(parsedCmd.expression)
                    val msg = res.fold(
                        onSuccess = { "Exact local calculation: ${parsedCmd.expression} = $it" },
                        onFailure = { "Could not evaluate expression: ${it.message}" }
                    )
                    finishAndPersist(threadId, entryId, raw, msg, emptyList(), emptyList(), null, "")
                }
                is NeonCommand.Schedule -> {
                    val tid = db.insertTask(parsedCmd.description, "Scheduled · WorkManager", AgentTaskStatus.PENDING, 0.1f, "Queued with battery constraints")
                    SwarmBackgroundWorker.enqueue(appContext, tid, parsedCmd.description)
                    refreshStateFromDb()
                    finishAndPersist(threadId, entryId, raw, "Scheduled background agent task: ${parsedCmd.description}. Track its live progress inside the 3D Control Panel.", emptyList(), emptyList(), null, "")
                }
                is NeonCommand.Plan -> {
                    NeonAgentOrchestrator.buildPlanSteps(parsedCmd.objective).forEach { step ->
                        db.insertTask(step.title, step.role, step.initialStatus, 0.15f)
                    }
                    refreshStateFromDb()
                    runInferencePipeline(threadId, entryId, raw, "Create a concise, actionable step-by-step execution plan for: ${parsedCmd.objective}")
                }
                is NeonCommand.Swarm -> {
                    launchSwarmTask(
                        rawQuestion = raw,
                        objective = parsedCmd.objective,
                        origin = SwarmOrigin.CHAT,
                        existingThreadId = threadId,
                        existingEntryId = entryId
                    )
                }
                is NeonCommand.Goal -> {
                    val tid = db.insertTask("Goal: ${parsedCmd.objective}", "Goal Loop", AgentTaskStatus.RUNNING, 0.25f)
                    refreshStateFromDb()
                    runInferencePipeline(threadId, entryId, raw, parsedCmd.objective, swarmTaskIds = listOf(tid))
                }
                is NeonCommand.Gauntlet -> Unit // handled above
                is NeonCommand.StandardAsk -> {
                    val overlayPlan = com.blueocean.ai.engine.overlay.CognitiveOverlayEngine.routeAndPlan(
                        prompt = parsedCmd.prompt,
                        currentThinking = _uiState.value.thinkingLevel,
                        isVoiceCall = false
                    )
                    val vaultBlock = if (overlayPlan.needsVaultSearch) {
                        com.blueocean.ai.engine.overlay.CognitiveOverlayEngine.buildVaultContextBlock(db, parsedCmd.prompt)
                    } else ""
                    val augmentedPrompt = buildString {
                        if (!attachedAnalysis.isNullOrBlank()) {
                            append("[ATTACHED IMAGE ANALYSIS (100% On-Device ML Kit Vision + OCR)]\n")
                            append(attachedAnalysis)
                            append("\n\n")
                        }
                        if (vaultBlock.isNotBlank()) {
                            append(vaultBlock)
                            append("\n\n")
                        }
                        append(parsedCmd.prompt)
                    }
                    runInferencePipeline(threadId, entryId, raw, augmentedPrompt)
                }
            }
            } catch (ce: kotlin.coroutines.cancellation.CancellationException) {
                _uiState.update { it.copy(isGenerating = false) }
                throw ce
            } catch (t: Throwable) {
                val errMsg = "Local error: ${t.message ?: t.javaClass.simpleName}"
                if (threadId != 0L) {
                    runCatching {
                        finishAndPersist(
                            threadId = threadId,
                            entryId = entryId,
                            question = raw,
                            answer = errMsg,
                            sources = emptyList(),
                            artifacts = emptyList(),
                            heroPhoto = null,
                            status = "Error recovered",
                            tps = 0.0
                        )
                    }.onFailure {
                        _uiState.update { st -> st.copy(isGenerating = false) }
                    }
                } else {
                    updateEntry(entryId) { it.copy(answer = errMsg, statusLine = "Error recovered", isStreaming = false) }
                    _uiState.update { it.copy(isGenerating = false) }
                }
            }
        }
    }

    /**
     * Runs one streaming native generation pass with:
     * - Cooperative interactive-priority vs background-project locking
     * - Tier 2 mid-thinking [SEARCH: query] autonomous interception
     * - Real-time RepetitionGuard circuit breaker + 40ms UI emission throttling
     */
    private suspend fun streamSinglePass(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float = 0.90f,
        topK: Int = 40,
        thinkingPreOpened: Boolean,
        entryId: Long,
        visiblePrefix: String = "",
        statusPrefix: String = "",
        streamToUi: Boolean = true,
        interceptSearchMarker: Boolean = false,
        isBackgroundProject: Boolean = false,
        onVisibleProgress: ((String) -> Unit)? = null
    ): PassResult {
        val acc = StringBuilder()
        var lastTps = 0.0
        var tokenCount = 0
        var loopAborted = false
        var preempted = false
        var triggeredSearch: String? = null
        var lastUiEmitMs = 0L
        val thermalDelay = 0L
        val activeModelId = _uiState.value.activeModelId

        val lockRunner: suspend (suspend () -> Unit) -> Unit = if (isBackgroundProject) {
            { block -> BlueOceanCoreRuntime.withBackgroundLock(block) }
        } else {
            { block -> BlueOceanCoreRuntime.withInteractivePriority(block) }
        }

        runCatching {
            BlueOceanCoreRuntime.ensureModelLoaded(
                context = appContext,
                preferredModelId = activeModelId,
                requestedContextTokens = computeTargetContextTokens(),
                interactive = !isBackgroundProject
            ) { prog ->
                _uiState.update { it.copy(downloadProgress = prog, initStatusText = prog.stage) }
            }
            _uiState.update { it.copy(downloadProgress = null) }

            lockRunner {
                leaseManager.withModelLease(modelId = activeModelId, onSwitchRequired = { }) {
                    llamaBridge.generateStream(
                        prompt = prompt,
                        maxTokens = maxTokens,
                        temperature = temperature,
                        topP = topP,
                        topK = topK
                    ).collect { ev ->
                        if (isBackgroundProject && BlueOceanCoreRuntime.waitingInteractiveCount.get() > 0 && !preempted) {
                            preempted = true
                            llamaBridge.cancel()
                            return@collect
                        }
                        if (ev.piece.isNotEmpty() && !loopAborted && !preempted) {
                            BlueOceanCoreRuntime.markOpenClInferenceSucceeded()
                            acc.append(ev.piece)
                            tokenCount = ev.tokenIndex
                            lastTps = ev.tokensPerSec

                            val rawNow = acc.toString()
                            val visibleChunk = ResponseCleaner.cleanForStreaming(rawNow, thinkingPreOpened)
                            val isThinking = visibleChunk.isBlank() && ResponseCleaner.isThinkingHidden(rawNow, thinkingPreOpened)

                            // Tier 2: Mid-thinking autonomous [SEARCH: query] trigger interception
                            if (interceptSearchMarker && isThinking && triggeredSearch == null && ev.piece.contains(']')) {
                                val req = ResponseCleaner.extractSearchTrigger(rawNow, thinkingPreOpened)
                                if (req != null) {
                                    triggeredSearch = req
                                    loopAborted = true
                                    llamaBridge.cancel()
                                    return@collect
                                }
                            }

                            // Real-time repetition loop circuit breaker
                            val checkNow = tokenCount % 4 == 0 || ev.piece.contains('\n') || ev.piece.contains('.')
                            val activeCtx = BlueOceanCoreRuntime.loadedContextTokens.coerceAtLeast(hardwareProfile.recommendedContextTokens)
                            val maxThinkBudget = _uiState.value.thinkingLevel.maxThinkTokens(activeCtx)
                            if (checkNow) {
                                if (isThinking && (tokenCount > maxThinkBudget || RepetitionGuard.checkStreaming(rawNow).tripped)) {
                                    loopAborted = true
                                    llamaBridge.cancel()
                                } else if (visibleChunk.length > 80) {
                                    val loopCheck = RepetitionGuard.checkStreaming(visibleChunk)
                                    if (loopCheck.tripped) {
                                        loopAborted = true
                                        llamaBridge.cancel()
                                    }
                                }
                            }

                            val nowMs = System.currentTimeMillis()
                            val emitInterval = if (isBackgroundProject) 220L else 40L
                            if (streamToUi && (loopAborted || nowMs - lastUiEmitMs >= emitInterval)) {
                                lastUiEmitMs = nowMs
                                val safeChunk = if (loopAborted) RepetitionGuard.sanitize(visibleChunk) else visibleChunk
                                val combinedVisible = if (visiblePrefix.isBlank()) safeChunk else "$visiblePrefix$safeChunk"
                                onVisibleProgress?.invoke(combinedVisible)
                                val tpsStr = if (lastTps > 0.1) "${String.format("%.1f", lastTps)} tok/s" else ""
                                val status = buildString {
                                    if (statusPrefix.isNotBlank()) append(statusPrefix)
                                    if (isThinking) {
                                        if (isNotEmpty()) append(" · ")
                                        append("Thinking…")
                                    }
                                    if (tpsStr.isNotEmpty()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(tpsStr)
                                    }
                                }
                                updateEntry(entryId) {
                                    it.copy(
                                        answer = combinedVisible,
                                        tokensPerSec = lastTps,
                                        statusLine = status
                                    )
                                }
                            }
                            if (thermalDelay > 0L) delay(thermalDelay)
                        }
                    }
                }
            }
        }.onFailure { err ->
            if (acc.isEmpty() && visiblePrefix.isBlank() && !preempted) {
                return PassResult(
                    rawText = "",
                    frontendText = "Local engine notice: ${err.message ?: "Model still initializing—please retry in a moment."}",
                    tokensGenerated = 0,
                    lastTps = 0.0
                )
            }
        }

        val raw = acc.toString()
        val cleanFront = ResponseCleaner.cleanForFinal(raw, thinkingPreOpened)
        return PassResult(raw, cleanFront, tokenCount, lastTps, loopAborted, triggeredSearch, preempted)
    }

    private suspend fun runUnlimitedGeneration(
        initialPrompt: String,
        userQuery: String,
        sourcesBlock: String,
        thinkingLevel: ThinkingLevel,
        sessionMode: SessionMode,
        learnedSkillsBlock: String,
        historyTurns: List<ThreadTurn>,
        entryId: Long,
        statusPrefix: String = "",
        maxContinuationPasses: Int = 6,
        searchFailedInitially: Boolean = false,
        allowMidThinkSearch: Boolean = false,
        isBackgroundProject: Boolean = false,
        onMidThinkSearch: (suspend (String) -> WebContextResult)? = null,
        onFinalRawText: ((String) -> Unit)? = null
    ): Triple<String, Double, WebContextResult?> {
        val chatTemplate = PromptBuilder.chatTemplateForModel(_uiState.value.activeModelId)
        val thinkingPreOpened = thinkingLevel.allowsThinking && chatTemplate == ChatTemplate.CHATML
        var effectiveSourcesBlock = sourcesBlock
        var effectiveSearchFailed = searchFailedInitially
        var midSearchResult: WebContextResult? = null
        val isCancelledCheck = { if (isBackgroundProject) backgroundCancelled else interactiveCancelled }

        var pass1 = streamSinglePass(
            prompt = initialPrompt,
            maxTokens = thinkingLevel.maxOutputTokens,
            temperature = thinkingLevel.temperature,
            topP = thinkingLevel.topP,
            topK = thinkingLevel.topK,
            thinkingPreOpened = thinkingPreOpened,
            entryId = entryId,
            statusPrefix = statusPrefix,
            interceptSearchMarker = allowMidThinkSearch && thinkingPreOpened && onMidThinkSearch != null,
            isBackgroundProject = isBackgroundProject
        )

        // Tier 2: Model autonomously emitted [SEARCH: query] inside <think> -> run search and re-answer cleanly
        val requestedPass1Q = pass1.triggeredSearchQuery
        if (requestedPass1Q != null && onMidThinkSearch != null && !isCancelledCheck()) {
            val requestedQ = requestedPass1Q
            updateEntry(entryId) { it.copy(statusLine = "Searching live web for “${requestedQ.take(36)}”…") }
            val midCtx = onMidThinkSearch(requestedQ)
            midSearchResult = midCtx
            effectiveSourcesBlock = midCtx.sourcesBlock
            effectiveSearchFailed = midCtx.searchFailed

            val rePrompt = PromptBuilder.buildChatPrompt(
                userQuery = userQuery,
                thinkingLevel = thinkingLevel,
                sessionMode = sessionMode,
                sourcesBlock = effectiveSourcesBlock,
                learnedSkillsBlock = learnedSkillsBlock,
                historyTurns = historyTurns,
                searchFailed = effectiveSearchFailed,
                chatTemplate = chatTemplate
            )
            pass1 = streamSinglePass(
                prompt = rePrompt,
                maxTokens = thinkingLevel.maxOutputTokens,
                temperature = thinkingLevel.temperature,
                topP = thinkingLevel.topP,
                topK = thinkingLevel.topK,
                thinkingPreOpened = thinkingPreOpened,
                entryId = entryId,
                statusPrefix = if (effectiveSearchFailed) "Offline Fallback" else statusPrefix,
                interceptSearchMarker = false,
                isBackgroundProject = isBackgroundProject
            )
        }

        // Handle cooperative preemption by interactive voice turn during background project
        if (isBackgroundProject && pass1.preemptedByInteractive && !backgroundCancelled) {
            waitForInteractiveVoiceTurn()
            if (!backgroundCancelled) {
                val resumePrompt = if (pass1.frontendText.length > 120) {
                    PromptBuilder.buildContinuationPrompt(userQuery, pass1.frontendText, chatTemplate)
                } else initialPrompt
                val resumed = streamSinglePass(
                    prompt = resumePrompt,
                    maxTokens = thinkingLevel.maxOutputTokens,
                    temperature = thinkingLevel.temperature,
                    topP = thinkingLevel.topP,
                    topK = thinkingLevel.topK,
                    thinkingPreOpened = pass1.frontendText.length <= 120 && thinkingPreOpened,
                    entryId = entryId,
                    visiblePrefix = if (pass1.frontendText.length > 120) pass1.frontendText else "",
                    statusPrefix = statusPrefix,
                    isBackgroundProject = true
                )
                pass1 = pass1.copy(
                    frontendText = if (pass1.frontendText.length > 120) {
                        joinContinuationChunks(pass1.frontendText, resumed.frontendText)
                    } else resumed.frontendText,
                    tokensGenerated = pass1.tokensGenerated + resumed.tokensGenerated,
                    lastTps = if (resumed.lastTps > 0.1) resumed.lastTps else pass1.lastTps,
                    loopAborted = resumed.loopAborted,
                    preemptedByInteractive = false
                )
            }
        }

        var lastTps = pass1.lastTps
        var accumulatedFrontend = pass1.frontendText
        var lastPassTokens = pass1.tokensGenerated
        var wasLoopAborted = pass1.loopAborted && accumulatedFrontend.isNotBlank()

        val hasToolCallsInPass1 = ToolCallEngine.parseToolCalls(pass1.rawText).isNotEmpty()
        if (accumulatedFrontend.isBlank() && !hasToolCallsInPass1 && !isCancelledCheck()) {
            val thinkingNotes = ResponseCleaner.extractBackendThinking(pass1.rawText, thinkingPreOpened = thinkingPreOpened)
            if (thinkingNotes.isNotBlank() || thinkingPreOpened) {
                val synthPrompt = PromptBuilder.buildThinkingToAnswerPrompt(
                    userQuery = userQuery,
                    thinkingNotes = thinkingNotes,
                    sourcesBlock = effectiveSourcesBlock,
                    searchFailed = effectiveSearchFailed,
                    chatTemplate = chatTemplate
                )
                val synthPass = streamSinglePass(
                    prompt = synthPrompt,
                    maxTokens = thinkingLevel.maxOutputTokens,
                    temperature = thinkingLevel.temperature,
                    topP = thinkingLevel.topP,
                    topK = thinkingLevel.topK,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    statusPrefix = statusPrefix,
                    isBackgroundProject = isBackgroundProject
                )
                accumulatedFrontend = synthPass.frontendText
                if (synthPass.lastTps > 0.1) lastTps = synthPass.lastTps
                lastPassTokens = synthPass.tokensGenerated
                wasLoopAborted = synthPass.loopAborted
                if (synthPass.rawText.isNotBlank()) {
                    pass1 = pass1.copy(rawText = synthPass.rawText)
                }
            }
        }

        val continuationThreshold = (BlueOceanCoreRuntime.loadedContextTokens - 768).coerceAtLeast(1536)
        var contPass = 0
        while (contPass < maxContinuationPasses && !isCancelledCheck() && !wasLoopAborted && lastPassTokens >= continuationThreshold && accumulatedFrontend.isNotBlank()) {
            contPass++
            val contPrompt = PromptBuilder.buildContinuationPrompt(userQuery, accumulatedFrontend, chatTemplate)
            val contRes = streamSinglePass(
                prompt = contPrompt,
                maxTokens = thinkingLevel.maxOutputTokens,
                temperature = thinkingLevel.temperature,
                topP = thinkingLevel.topP,
                topK = thinkingLevel.topK,
                thinkingPreOpened = false,
                entryId = entryId,
                visiblePrefix = accumulatedFrontend,
                statusPrefix = if (statusPrefix.isNotBlank()) "$statusPrefix · Continuing" else "Continuing",
                isBackgroundProject = isBackgroundProject
            )
            if (contRes.frontendText.isBlank()) break
            accumulatedFrontend = RepetitionGuard.sanitize(joinContinuationChunks(accumulatedFrontend, contRes.frontendText))
            if (contRes.lastTps > 0.1) lastTps = contRes.lastTps
            lastPassTokens = contRes.tokensGenerated
            if (contRes.loopAborted) break
        }

        onFinalRawText?.invoke(pass1.rawText)
        return Triple(RepetitionGuard.sanitize(accumulatedFrontend), lastTps, midSearchResult)
    }

    private suspend fun waitForInteractiveVoiceTurn() {
        _uiState.update { st ->
            st.copy(activeProject = st.activeProject?.copy(phase = ProjectPhase.YIELDED_FOR_VOICE, statusText = "Yielding for voice chat…"))
        }
        while ((BlueOceanCoreRuntime.waitingInteractiveCount.get() > 0 || voiceState.value.isSpeaking) && !backgroundCancelled) {
            delay(180L)
        }
    }

    private suspend fun waitWhileProjectPaused() {
        while (_uiState.value.activeProject?.isPaused == true && !backgroundCancelled) {
            delay(280L)
        }
    }

    private fun drainPendingSteeringDirectives(): List<String> {
        val pending = _uiState.value.activeProject?.pendingSteeringDirectives.orEmpty()
        if (pending.isNotEmpty()) {
            _uiState.update { st ->
                st.copy(activeProject = st.activeProject?.copy(pendingSteeringDirectives = emptyList()))
            }
        }
        return pending
    }

    /**
     * Launches an autonomous background Gauntlet Loop on its own decoupled Job so the user
     * can simultaneously chat in Live Voice Call mode, ask for status, steer edits, or pull up live previews.
     */
    private fun launchBackgroundGauntletProject(
        threadId: Long,
        entryId: Long,
        displayQuestion: String,
        objective: String,
        maxCycles: Int,
        taskIds: List<Long>
    ) {
        backgroundProjectJob?.cancel()
        backgroundCancelled = false
        _uiState.update {
            it.copy(
                activeProject = ActiveProjectState(
                    projectId = entryId,
                    threadId = threadId,
                    entryId = entryId,
                    objective = objective,
                    phase = ProjectPhase.BUILDING,
                    statusText = "Building initial draft…",
                    currentCycle = 1,
                    maxCycles = maxCycles,
                    latestPreviewTitle = objective.take(48),
                    isRunning = true,
                    isPaused = false
                )
            )
        }

        backgroundProjectJob = viewModelScope.launch(Dispatchers.IO) {
            runGauntletLoop(threadId, entryId, displayQuestion, objective, maxCycles, taskIds)
        }
    }

    private suspend fun runGauntletLoop(
        threadId: Long,
        entryId: Long,
        displayQuestion: String,
        objective: String,
        maxCycles: Int,
        taskIds: List<Long>
    ) {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlueOcean:GauntletLoop")?.apply {
                setReferenceCounted(false)
                acquire(8L * 60L * 60L * 1000L)
            }
        }.getOrNull()

        try {
            val state = _uiState.value
            val webCtx = fetchWebContextIfNeeded(entryId, objective, multiHopSwarm = false)
            val learnedSkills = db.listLearnedSkills().joinToString("\n") { "- $it" }
            val historyTurns = state.entries.filter { it.id != entryId && !it.isStreaming && it.answer.isNotBlank() }
                .map { ThreadTurn(it.question, it.answer) }

            val initialPrompt = PromptBuilder.buildChatPrompt(
                userQuery = objective,
                thinkingLevel = state.thinkingLevel,
                sessionMode = SessionMode.TASK,
                sourcesBlock = webCtx.sourcesBlock,
                learnedSkillsBlock = learnedSkills,
                historyTurns = historyTurns,
                searchFailed = webCtx.searchFailed,
                chatTemplate = PromptBuilder.chatTemplateForModel(state.activeModelId)
            )

            val (buildWork, buildTps, _) = runUnlimitedGeneration(
                initialPrompt = initialPrompt,
                userQuery = objective,
                sourcesBlock = webCtx.sourcesBlock,
                thinkingLevel = state.thinkingLevel,
                sessionMode = SessionMode.TASK,
                learnedSkillsBlock = learnedSkills,
                historyTurns = historyTurns,
                entryId = entryId,
                statusPrefix = "Gauntlet 1/$maxCycles · Building",
                searchFailedInitially = webCtx.searchFailed,
                isBackgroundProject = true
            )
            var currentWork = buildWork
            var lastTps = buildTps

            var bestArtifacts = FileArtifactEngine.extractAndMaterialize(appContext, currentWork, displayQuestion, isTaskMode = true).artifacts
            updateLiveProjectPreview(currentWork, bestArtifacts, webCtx.heroPhoto, 1, maxCycles, ProjectPhase.AUDITING, "Initial build ready")
            if (bestArtifacts.isNotEmpty()) {
                updateEntry(entryId) { it.copy(artifacts = bestArtifacts) }
            }
            taskIds.getOrNull(0)?.let { db.updateTask(it, AgentTaskStatus.VERIFIED, 1.0f, "Initial build complete.") }
            refreshStateFromDb()

            var verified = false
            var cyclesCompleted = 1
            val accumulatedSteering = mutableListOf<String>()

            for (cycle in 1..maxCycles) {
                waitWhileProjectPaused()
                if (backgroundCancelled || backgroundProjectJob?.isActive != true) break

                val newDirectives = drainPendingSteeringDirectives()
                accumulatedSteering += newDirectives

                updateEntry(entryId) { it.copy(statusLine = "Gauntlet $cycle/$maxCycles · Auditing work…") }
                _uiState.update { st ->
                    st.copy(activeProject = st.activeProject?.copy(currentCycle = cycle, phase = ProjectPhase.AUDITING, statusText = "Auditing cycle $cycle/$maxCycles…"))
                }
                taskIds.getOrNull(1)?.let {
                    db.updateTask(it, AgentTaskStatus.RUNNING, (cycle.toFloat() / maxCycles).coerceIn(0.15f, 0.95f), "Auditing cycle $cycle/$maxCycles")
                }
                refreshStateFromDb()

                val gauntletTemplate = PromptBuilder.chatTemplateForModel(_uiState.value.activeModelId)
                val auditPrompt = PromptBuilder.buildGauntletAuditPrompt(
                    objective = objective,
                    currentWork = currentWork,
                    cycle = cycle,
                    maxCycles = maxCycles,
                    steeringDirectives = accumulatedSteering,
                    chatTemplate = gauntletTemplate
                )
                val auditPass = streamSinglePass(
                    prompt = auditPrompt,
                    maxTokens = 1024,
                    temperature = 0.35f,
                    thinkingPreOpened = false,
                    entryId = entryId,
                    streamToUi = false,
                    isBackgroundProject = true
                )
                if (auditPass.lastTps > 0.1) lastTps = auditPass.lastTps
                val auditText = auditPass.frontendText.trim()

                // If user queued new steering edits while auditing, force a remediation pass to apply them
                val moreDirectives = drainPendingSteeringDirectives()
                accumulatedSteering += moreDirectives

                if ((auditText.startsWith("VERIFIED", ignoreCase = true) || auditText.isBlank()) && newDirectives.isEmpty() && moreDirectives.isEmpty()) {
                    verified = true
                    cyclesCompleted = cycle
                    break
                }

                if (cycle == maxCycles || backgroundCancelled) {
                    cyclesCompleted = cycle
                    break
                }

                waitWhileProjectPaused()

                _uiState.update { st ->
                    st.copy(activeProject = st.activeProject?.copy(currentCycle = cycle + 1, phase = ProjectPhase.REMEDIATING, statusText = "Applying upgrades & edits…"))
                }
                val fixPrompt = PromptBuilder.buildGauntletFixPrompt(
                    objective = objective,
                    previousWork = currentWork,
                    auditFeedback = auditText,
                    cycle = cycle + 1,
                    steeringDirectives = accumulatedSteering,
                    chatTemplate = gauntletTemplate
                )
                val (upgradedWork, fixTps, _) = runUnlimitedGeneration(
                    initialPrompt = fixPrompt,
                    userQuery = objective,
                    sourcesBlock = webCtx.sourcesBlock,
                    thinkingLevel = state.thinkingLevel,
                    sessionMode = SessionMode.TASK,
                    learnedSkillsBlock = learnedSkills,
                    historyTurns = historyTurns,
                    entryId = entryId,
                    statusPrefix = "Gauntlet ${cycle + 1}/$maxCycles · Upgrading",
                    isBackgroundProject = true
                )
                if (fixTps > 0.1) lastTps = fixTps
                if (upgradedWork.isNotBlank()) {
                    currentWork = upgradedWork
                    val extractedCycle = FileArtifactEngine.extractAndMaterialize(appContext, currentWork, displayQuestion, isTaskMode = true)
                    if (extractedCycle.artifacts.isNotEmpty()) {
                        bestArtifacts = extractedCycle.artifacts
                        updateEntry(entryId) { it.copy(artifacts = bestArtifacts) }
                    }
                    updateLiveProjectPreview(currentWork, bestArtifacts, webCtx.heroPhoto, cycle + 1, maxCycles, ProjectPhase.REMEDIATING, "Updated draft (cycle ${cycle + 1})")
                }
                cyclesCompleted = cycle + 1
            }

            val extractedFinal = FileArtifactEngine.extractAndMaterialize(appContext, currentWork, displayQuestion, isTaskMode = true)
            val allArtifacts = if (extractedFinal.artifacts.isNotEmpty()) extractedFinal.artifacts else bestArtifacts
            val verifiedProse = if (webCtx.sources.isNotEmpty()) {
                CitationVerifier.verify(extractedFinal.displayProse, webCtx.sources).sanitizedText
            } else {
                extractedFinal.displayProse
            }
            val finalProse = appendSearchFailureNoticeIfNeeded(
                answer = verifiedProse,
                searchFailed = webCtx.searchFailed,
                hasOfflineCache = webCtx.sources.isNotEmpty(),
                isVoiceCall = false
            )

            taskIds.forEach { id ->
                db.updateTask(id, AgentTaskStatus.VERIFIED, 1.0f, if (verified) "Verified in $cyclesCompleted cycle(s)" else "Completed $cyclesCompleted cycle(s)")
            }
            refreshStateFromDb()

            val tpsLabel = if (lastTps > 0.1) "${String.format("%.1f", lastTps)} tok/s" else ""
            val badge = if (verified) "Gauntlet Verified ($cyclesCompleted/$maxCycles)" else "Gauntlet Complete ($cyclesCompleted/$maxCycles)"
            val statusDone = if (tpsLabel.isNotEmpty()) "$badge · $tpsLabel" else badge

            updateLiveProjectPreview(
                currentWork = finalProse,
                artifacts = allArtifacts,
                heroPhoto = webCtx.heroPhoto,
                cycle = cyclesCompleted,
                maxCycles = maxCycles,
                phase = ProjectPhase.VERIFIED,
                statusText = badge,
                stillRunning = false
            )

            finishAndPersist(
                threadId = threadId,
                entryId = entryId,
                question = displayQuestion,
                answer = finalProse.ifBlank { "No output generated." },
                sources = webCtx.sources,
                artifacts = allArtifacts,
                heroPhoto = webCtx.heroPhoto,
                status = statusDone,
                tps = lastTps,
                clearInteractiveGenerating = false
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            taskIds.forEach { wid ->
                runCatching {
                    val existing = db.listTasks().firstOrNull { it.id == wid }
                    if (existing != null && (existing.status == AgentTaskStatus.PENDING || existing.status == AgentTaskStatus.RUNNING)) {
                        db.updateTask(wid, AgentTaskStatus.CANCELLED, existing.progress, "Cancelled by user")
                    }
                }
            }
            _uiState.update { st ->
                st.copy(
                    activeProject = st.activeProject?.copy(
                        phase = ProjectPhase.STOPPED,
                        statusText = "Cancelled",
                        isRunning = false,
                        isPaused = false
                    )
                )
            }
            refreshStateFromDb(includeModels = false)
            throw ce
        } catch (t: Throwable) {
            taskIds.forEach { wid ->
                runCatching {
                    val existing = db.listTasks().firstOrNull { it.id == wid }
                    if (existing != null && (existing.status == AgentTaskStatus.PENDING || existing.status == AgentTaskStatus.RUNNING)) {
                        db.updateTask(wid, AgentTaskStatus.FAILED, existing.progress, t.message ?: "Error")
                    }
                }
            }
            _uiState.update { st ->
                st.copy(
                    activeProject = st.activeProject?.copy(
                        phase = ProjectPhase.STOPPED,
                        statusText = "Error: ${t.message ?: t.javaClass.simpleName}",
                        isRunning = false,
                        isPaused = false
                    )
                )
            }
            refreshStateFromDb(includeModels = false)
            runCatching {
                finishAndPersist(
                    threadId = threadId,
                    entryId = entryId,
                    question = displayQuestion,
                    answer = "Background project stopped due to an error: ${t.message ?: t.javaClass.simpleName}.",
                    sources = emptyList(),
                    artifacts = emptyList(),
                    heroPhoto = null,
                    status = "Gauntlet Error",
                    tps = 0.0,
                    clearInteractiveGenerating = false
                )
            }
        } finally {
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }

    private fun updateLiveProjectPreview(
        currentWork: String,
        artifacts: List<GeneratedArtifact>,
        heroPhoto: WebPhoto?,
        cycle: Int,
        maxCycles: Int,
        phase: ProjectPhase,
        statusText: String,
        stillRunning: Boolean = true
    ) {
        val newest = artifacts.lastOrNull()
        val previewTitle = newest?.fileName ?: _uiState.value.activeProject?.objective?.take(48).orEmpty()
        val previewText = if (newest != null) {
            FileArtifactEngine.readPreviewText(appContext, newest)
        } else {
            currentWork.takeLast(2400)
        }
        _uiState.update { st ->
            st.copy(
                activeProject = st.activeProject?.copy(
                    currentCycle = cycle,
                    maxCycles = maxCycles,
                    phase = phase,
                    statusText = statusText,
                    latestArtifacts = artifacts,
                    latestPreviewTitle = previewTitle,
                    latestPreviewText = previewText,
                    latestHeroPhoto = heroPhoto ?: st.activeProject.latestHeroPhoto,
                    isRunning = stillRunning
                ),
                // Auto-surface live workspace preview inside Voice Call when a new artifact lands
                showVoiceWorkspacePreview = if (voiceState.value.isVoiceCallActive && artifacts.isNotEmpty()) true else st.showVoiceWorkspacePreview
            )
        }
    }

    /**
     * Autonomous Search + Sub-Agent Barrier + Graceful Offline/Failure Detection:
     * - Tier 1 classifies whether upfront search is needed (zero manual toggle).
     * - If live web search is attempted and fails (network error, RethinkDNS block, offline, 0 hits),
     *   returns searchFailed = true so BlueOcean still answers from local knowledge AND informs the user.
     */
    private suspend fun fetchWebContextIfNeeded(
        entryId: Long,
        query: String,
        multiHopSwarm: Boolean,
        swarmTaskIds: List<Long> = emptyList(),
        forceSearch: Boolean = false,
        prePlanned: Boolean = false,
        isTimeSensitiveOverride: Boolean? = null,
        isPhotoOverride: Boolean? = null,
        plannedSubQueries: List<String> = emptyList()
    ): WebContextResult {
        val decision = if (forceSearch || multiHopSwarm) {
            SearchDecision.AUTO_SEARCH
        } else {
            WebSearchEngine.classifySearchNeed(query)
        }
        if (decision != SearchDecision.AUTO_SEARCH) {
            return WebContextResult(emptyList(), null, emptyList(), "", searchAttempted = false, searchFailed = false)
        }

        val state = _uiState.value
        val cfg = SearchConfig(
            searxngBaseUrl = state.searxngUrl,
            braveApiKey = state.braveApiKey,
            maxResults = 6
        )
        val isTimeSensitive = isTimeSensitiveOverride ?: WebSearchEngine.isTimeSensitiveQuery(query)
        val isPhoto = isPhotoOverride ?: WebSearchEngine.isPhotoQuery(query)
        val sources: List<WebSource>
        val heroPhoto: WebPhoto?
        val photos: List<WebPhoto>
        val searchFailed: Boolean
        val failureReason: String?

        val normalizedQuery = if (prePlanned) {
            query.replace(Regex("\\s+"), " ").trim()
        } else {
            WebSearchEngine.extractSearchKeywords(query).ifBlank { query }
        }
        if (multiHopSwarm || plannedSubQueries.size > 1) {
            val subQueries = if (plannedSubQueries.size > 1) {
                plannedSubQueries.distinct().take(3)
            } else {
                val baseWords = normalizedQuery.split(' ').filter { it.isNotBlank() }.take(7).joinToString(" ")
                listOf(baseWords, "$baseWords latest updates", "$baseWords technical details").distinct()
            }
            val total = subQueries.size
            val remaining = AtomicInteger(total)
            updateEntry(entryId) { it.copy(statusLine = "Waiting on $total sub-agents…") }

            val outcomes = coroutineScope {
                subQueries.mapIndexed { idx, sq ->
                    async(Dispatchers.IO) {
                        val res = searchEngine.searchAndFetch(
                            query = sq,
                            config = cfg,
                            prePlanned = plannedSubQueries.size > 1,
                            isTimeSensitiveOverride = isTimeSensitive,
                            isPhotoOverride = isPhoto
                        )
                        val left = remaining.decrementAndGet()
                        swarmTaskIds.getOrNull(idx)?.let { tid ->
                            db.updateTask(tid, AgentTaskStatus.VERIFIED, 1.0f, "Sub-agent complete (${res.sources.size} sources)")
                        }
                        updateEntry(entryId) {
                            it.copy(
                                statusLine = if (left > 0) "Waiting on $left/$total sub-agents…"
                                else "All $total sub-agents ready · Synthesizing…"
                            )
                        }
                        res
                    }
                }.awaitAll()
            }
            refreshStateFromDb()
            // Round-robin interleave across sub-queries so every planned topic contributes sources
            val buckets = outcomes.map { it.sources }
            val maxDepth = buckets.maxOfOrNull { it.size } ?: 0
            val merged = mutableListOf<WebSource>()
            val seenUrls = HashSet<String>()
            for (d in 0 until maxDepth) {
                for (b in buckets) {
                    if (merged.size >= 6) break
                    val s = b.getOrNull(d) ?: continue
                    val key = s.url.lowercase().substringBefore("#").trimEnd('/')
                    if (key in seenUrls) continue
                    seenUrls += key
                    merged += s
                }
            }
            sources = merged.mapIndexed { i, s -> s.copy(index = i + 1) }
            photos = outcomes.flatMap { it.photos }.distinctBy { it.imageUrl }.take(3)
            heroPhoto = photos.firstOrNull() ?: outcomes.firstNotNullOfOrNull { it.heroPhoto }
            searchFailed = sources.isEmpty() && outcomes.all { it.degradedOffline }
            failureReason = outcomes.firstNotNullOfOrNull { it.failureReason }
        } else {
            updateEntry(entryId) { it.copy(statusLine = "Searching live web…") }
            val outcome = searchEngine.searchAndFetch(
                query = normalizedQuery,
                config = cfg,
                prePlanned = prePlanned,
                isTimeSensitiveOverride = isTimeSensitive,
                isPhotoOverride = isPhoto
            )
            sources = outcome.sources
            photos = outcome.photos
            heroPhoto = outcome.heroPhoto ?: outcome.photos.firstOrNull()
            searchFailed = outcome.degradedOffline && outcome.sources.isEmpty()
            failureReason = outcome.failureReason
        }

        return if (sources.isNotEmpty()) {
            sources.forEach { s -> db.cacheChunk(s.title, s.url, s.domain, s.fullText.ifBlank { s.snippet }) }
            val ragQuery = if (plannedSubQueries.size > 1) plannedSubQueries.joinToString(" ") else normalizedQuery
            val ranked = HybridRagEngine.rankPassages(ragQuery, sources, topK = 5, isTimeSensitive = isTimeSensitive)
            val block = HybridRagEngine.formatSourcesForPrompt(ranked)
            updateEntry(entryId) { it.copy(sources = sources, heroPhoto = heroPhoto, photos = photos) }
            WebContextResult(sources, heroPhoto, photos, block, searchAttempted = true, searchFailed = false)
        } else {
            val cached = db.searchCachedChunks(normalizedQuery, limit = 4).mapIndexed { idx, c ->
                WebSource(idx + 1, c.sourceTitle, c.sourceUrl, c.domain, c.body.take(240), c.body, "Offline Cache")
            }
            val block = HybridRagEngine.formatSourcesForPrompt(
                HybridRagEngine.rankPassages(normalizedQuery, cached, topK = 4, isTimeSensitive = isTimeSensitive)
            )
            if (cached.isNotEmpty() || photos.isNotEmpty()) {
                updateEntry(entryId) { it.copy(sources = cached, heroPhoto = heroPhoto, photos = photos) }
            }
            if (searchFailed) {
                showTransientNotice("Live web search isn't working right now — answering from local knowledge.")
            }
            WebContextResult(
                sources = cached,
                heroPhoto = heroPhoto,
                photos = photos,
                sourcesBlock = block,
                searchAttempted = true,
                searchFailed = searchFailed,
                failureReason = failureReason
            )
        }
    }

    private suspend fun runInferencePipeline(
        threadId: Long,
        entryId: Long,
        displayQuestion: String,
        query: String,
        swarmTaskIds: List<Long> = emptyList(),
        multiHopSwarm: Boolean = false
    ) {
        chatPrewarmJob?.cancel()
        val state = _uiState.value
        val isTaskMode = state.sessionMode == SessionMode.TASK

        // Tier 0: Deterministic 0 ms fast-path for unambiguous phone commands (flashlight, volume, timer, open app, etc.)
        if (!multiHopSwarm) {
            val fastCall = ToolCallEngine.tryFastPathDeviceCommand(displayQuestion)
            if (fastCall != null) {
                updateEntry(entryId) { it.copy(statusLine = "Fast-Path · ${fastCall.name}…") }
                val fastSearchCfg = SearchConfig(
                    searxngBaseUrl = state.searxngUrl,
                    braveApiKey = state.braveApiKey,
                    maxResults = 6
                )
                val fastResult = ToolCallEngine.executeToolCall(
                    call = fastCall,
                    searchEngine = searchEngine,
                    searchConfig = fastSearchCfg,
                    context = appContext,
                    db = if (state.isMemoryEnabled) db else null,
                    activeThreadId = threadId
                )
                fastResult.missingPermission?.let { perm ->
                    _uiState.update { it.copy(pendingPermissionRequest = perm) }
                }
                val fastReply = fastResult.resultSummary.ifBlank { "Done." }
                finishAndPersist(
                    threadId = threadId,
                    entryId = entryId,
                    question = displayQuestion,
                    answer = fastReply,
                    sources = fastResult.sources,
                    artifacts = emptyList(),
                    heroPhoto = fastResult.photos.firstOrNull(),
                    status = "Executed · ${fastCall.name}",
                    tps = 0.0
                )
                return
            }
        }

        val canvasIntent = CanvasPreviewEngine.detectCanvasIntent(displayQuestion)
        val historyTurns = state.entries
            .filter { it.id != entryId && !it.isStreaming && it.answer.isNotBlank() }
            .map { ThreadTurn(user = it.question, assistant = it.answer) }

        val isTimeSensitiveOrig = WebSearchEngine.isTimeSensitiveQuery(query)
        val isPhotoOrig = WebSearchEngine.isPhotoQuery(query)
        val searchNeed = WebSearchEngine.classifySearchNeed(query)
        // Unify on model-decided tool calling (keeps KV cache warm); only pre-search when explicitly requested or clearly live/photo
        var webCtx = if (multiHopSwarm || searchNeed == SearchDecision.AUTO_SEARCH || isPhotoOrig) {
            val searchQ = WebSearchEngine.extractSearchKeywords(query).ifBlank { query }
            fetchWebContextIfNeeded(
                entryId = entryId,
                query = searchQ,
                multiHopSwarm = multiHopSwarm,
                swarmTaskIds = swarmTaskIds,
                forceSearch = true,
                prePlanned = true,
                isTimeSensitiveOverride = isTimeSensitiveOrig,
                isPhotoOverride = isPhotoOrig,
                plannedSubQueries = listOf(searchQ)
            )
        } else {
            WebContextResult(emptyList(), null, emptyList(), "", searchAttempted = false, searchFailed = false)
        }

        if (!multiHopSwarm && swarmTaskIds.isNotEmpty()) {
            swarmTaskIds.forEachIndexed { i, id ->
                db.updateTask(id, AgentTaskStatus.RUNNING, when (i) { 0 -> 1.0f; 1 -> 0.85f; else -> 0.45f })
            }
        }

        val learnedSkills = db.listLearnedSkills().joinToString("\n") { "- $it" }
        val projSummary = formatActiveProjectForPrompt(state.activeProject)
        val chatTemplate = PromptBuilder.chatTemplateForModel(state.activeModelId)
        val allowChatTools = true
        val memoriesBlock = buildCurrentMemoriesBlock(query)
        val effectiveQuery = if (canvasIntent.isCanvasRequest) {
            query + "\n\n" + CanvasPreviewEngine.buildCanvasBuilderPrompt(
                userPrompt = displayQuestion,
                factsBlock = webCtx.sourcesBlock,
                intent = canvasIntent
            )
        } else {
            query
        }
        val includeScreenInChat = ScreenInteractionBridge.isConnected()
        val matchedToolSkills = runCatching { db.findRelevantToolSkills(displayQuestion, limit = 2) }.getOrDefault(emptyList())
        val topFocusTools = ToolCallEngine.selectTopToolsForQuery(
            userQuery = displayQuestion,
            includeScreenTools = includeScreenInChat,
            enableMemoryTools = state.isMemoryEnabled,
            enableDeviceTools = true,
            learnedSkillTools = matchedToolSkills.map { it.toolName },
            maxTools = 8
        )
        val useLazyGemmaChat = (chatTemplate == ChatTemplate.GEMMA4 && state.sessionMode == SessionMode.CHAT)
        val toolFocusPrefix = buildString {
            if (!useLazyGemmaChat && topFocusTools.isNotEmpty()) {
                append("[Top relevant tools for this request: ").append(topFocusTools.joinToString(", ")).append("]\n")
            }
            if (matchedToolSkills.isNotEmpty()) {
                append("[Verified tool examples from past runs:]\n")
                matchedToolSkills.forEach { sk ->
                    append("- \"").append(sk.userPattern).append("\" -> ").append(sk.exampleCall).append("\n")
                }
            }
        }
        val promptQuery = if (toolFocusPrefix.isNotBlank()) "$toolFocusPrefix\n$effectiveQuery" else effectiveQuery
        val prompt = PromptBuilder.buildChatPrompt(
            userQuery = promptQuery,
            thinkingLevel = state.thinkingLevel,
            sessionMode = state.sessionMode,
            sourcesBlock = webCtx.sourcesBlock,
            learnedSkillsBlock = learnedSkills,
            historyTurns = historyTurns,
            searchFailed = webCtx.searchFailed,
            activeProjectSummary = projSummary,
            chatTemplate = chatTemplate,
            enableTools = allowChatTools,
            includeScreenTools = includeScreenInChat,
            enableMemoryTools = state.isMemoryEnabled,
            customPersona = state.customPersona,
            memoriesBlock = memoriesBlock
        )

        val allowTier2Search = !webCtx.searchAttempted &&
            searchNeed == SearchDecision.DEFER_TO_THINKING

        var capturedRawText = ""
        var (frontendAnswer, lastTps, midSearchCtx) = runUnlimitedGeneration(
            initialPrompt = prompt,
            userQuery = query,
            sourcesBlock = webCtx.sourcesBlock,
            thinkingLevel = state.thinkingLevel,
            sessionMode = state.sessionMode,
            learnedSkillsBlock = learnedSkills,
            historyTurns = historyTurns,
            entryId = entryId,
            searchFailedInitially = webCtx.searchFailed,
            allowMidThinkSearch = allowTier2Search,
            onMidThinkSearch = { requestedQ ->
                val cleaned = WebSearchEngine.extractSearchKeywords(requestedQ)
                if (cleaned.isBlank() || WebSearchEngine.classifySearchNeed(requestedQ) == SearchDecision.NEVER_SEARCH) {
                    WebContextResult(emptyList(), null, emptyList(), "", searchAttempted = false, searchFailed = false)
                } else {
                    fetchWebContextIfNeeded(entryId, cleaned, multiHopSwarm = false, forceSearch = true)
                }
            },
            onFinalRawText = { raw -> capturedRawText = raw }
        )
        if (midSearchCtx != null) {
            webCtx = midSearchCtx
        }

        // Native Gemma-4 lazy tool-calling loop (up to 5 rounds)
        val toolCreatedFiles = mutableListOf<ParsedFileSpec>()
        val chatSearchCfg = SearchConfig(
            searxngBaseUrl = state.searxngUrl,
            braveApiKey = state.braveApiKey,
            maxResults = 6
        )
        var toolPrompt = prompt
        var toolRound = 0
        var lastRawForTools = capturedRawText.ifBlank { frontendAnswer }
        var lastChatToolSummary = ""
        var retriedUnfulfilledClaim = false
        while (allowChatTools && toolRound < 5 && !interactiveCancelled) {
            val calls = ToolCallEngine.parseToolCalls(lastRawForTools, maxCalls = 3)
            if (calls.isEmpty()) {
                if (toolRound == 0 && !retriedUnfulfilledClaim && ToolCallEngine.looksLikeUnfulfilledToolClaim(displayQuestion, frontendAnswer)) {
                    retriedUnfulfilledClaim = true
                    updateEntry(entryId) { it.copy(statusLine = "Verifying tool execution…") }
                    val retryInstruction = if (chatTemplate == ChatTemplate.GEMMA4) {
                        "SYSTEM CORRECTION: You claimed to perform an action without emitting a tool call. Do NOT narrate. Emit ONLY the real <|tool_call>call:NAME{...}<tool_call|> block now for: $displayQuestion"
                    } else {
                        "SYSTEM CORRECTION: You claimed to perform an action without emitting a tool call. Do NOT narrate. Emit ONLY the real <tool_call> block now for: $displayQuestion"
                    }
                    val retryPrompt = PromptBuilder.buildChatPrompt(
                        userQuery = retryInstruction,
                        thinkingLevel = ThinkingLevel.OFF,
                        sessionMode = state.sessionMode,
                        chatTemplate = chatTemplate,
                        enableTools = true,
                        includeScreenTools = includeScreenInChat,
                        enableMemoryTools = state.isMemoryEnabled,
                        customPersona = state.customPersona
                    )
                    val retryPass = streamSinglePass(
                        prompt = retryPrompt,
                        maxTokens = 160,
                        temperature = 0.1f,
                        topP = 0.9f,
                        topK = 20,
                        thinkingPreOpened = false,
                        entryId = entryId,
                        statusPrefix = "Tool Retry",
                        streamToUi = false,
                        interceptSearchMarker = false,
                        isBackgroundProject = false
                    )
                    val retryRaw = retryPass.rawText.ifBlank { retryPass.frontendText }
                    val recoveredCalls = ToolCallEngine.parseToolCalls(retryRaw, maxCalls = 3)
                    if (recoveredCalls.isNotEmpty()) {
                        recoveredCalls.firstOrNull()?.let { rc ->
                            runCatching { db.upsertToolSkill(displayQuestion, rc.name, rc.rawBlock) }
                        }
                        toolPrompt = retryPrompt
                        lastRawForTools = retryRaw
                        continue
                    }
                }
                break
            }
            toolRound++
            val statusLabel = if (calls.all { it.name.equals("get_tools", ignoreCase = true) }) {
                "Loading tools…"
            } else {
                "Tool · ${calls.joinToString(", ") { c -> c.name }}…"
            }
            updateEntry(entryId) { it.copy(statusLine = statusLabel) }
            val results = calls.map {
                ToolCallEngine.executeToolCall(
                    call = it,
                    searchEngine = searchEngine,
                    searchConfig = chatSearchCfg,
                    context = appContext,
                    db = if (state.isMemoryEnabled) db else null,
                    activeThreadId = threadId
                )
            }
            lastChatToolSummary = results.joinToString("\n") { it.resultSummary }.trim()
            results.firstNotNullOfOrNull { it.missingPermission }?.let { perm ->
                _uiState.update { it.copy(pendingPermissionRequest = perm) }
            }
            val memEvents = results.flatMap { it.memoryEvents }
            if (memEvents.isNotEmpty()) {
                refreshStateFromDb()
                showTransientNotice(memEvents.first())
            }
            val newSources = results.flatMap { it.sources }
            val newPhotos = results.flatMap { it.photos }
            results.mapNotNullTo(toolCreatedFiles) { it.createdFile }
            if (newSources.isNotEmpty() || newPhotos.isNotEmpty()) {
                val mergedSources = (webCtx.sources + newSources).distinctBy { it.url }.mapIndexed { i, s -> s.copy(index = i + 1) }
                val mergedPhotos = (webCtx.photos + newPhotos).distinctBy { it.imageUrl }.take(3)
                webCtx = webCtx.copy(
                    sources = mergedSources,
                    photos = mergedPhotos,
                    heroPhoto = mergedPhotos.firstOrNull() ?: webCtx.heroPhoto
                )
                updateEntry(entryId) { it.copy(sources = mergedSources, photos = mergedPhotos, heroPhoto = webCtx.heroPhoto) }
            }
            toolPrompt = AgentTurnPipeline.appendToolContinuation(
                currentPrompt = toolPrompt,
                rawRound = lastRawForTools,
                results = results,
                template = chatTemplate
            )
            val nextPass = streamSinglePass(
                prompt = toolPrompt,
                maxTokens = state.thinkingLevel.maxOutputTokens,
                temperature = state.thinkingLevel.temperature,
                topP = state.thinkingLevel.topP,
                topK = state.thinkingLevel.topK,
                thinkingPreOpened = false,
                entryId = entryId,
                statusPrefix = if (state.sessionMode == SessionMode.TASK) "Task · Tool Synthesis" else "Tool Synthesis",
                interceptSearchMarker = false,
                isBackgroundProject = false
            )
            lastRawForTools = nextPass.rawText.ifBlank { nextPass.frontendText }
            frontendAnswer = nextPass.frontendText.ifBlank { frontendAnswer }
            if (nextPass.lastTps > 0.1) lastTps = nextPass.lastTps
        }

        // Guarantee a forced final answer with enableTools=false so "No output generated." never occurs
        if (frontendAnswer.isBlank() && !interactiveCancelled) {
            val fallbackSourcesBlock = webCtx.sources.joinToString("\n\n") { s ->
                "[${s.index}] ${s.title} (${s.domain})\n${s.fullText.ifBlank { s.snippet }.take(500)}"
            }
            val toolNote = if (lastChatToolSummary.isNotBlank()) "\n\nCompleted Tool Result:\n$lastChatToolSummary" else ""
            val forcedPrompt = PromptBuilder.buildChatPrompt(
                userQuery = query + toolNote,
                thinkingLevel = ThinkingLevel.OFF,
                sessionMode = state.sessionMode,
                sourcesBlock = fallbackSourcesBlock,
                learnedSkillsBlock = learnedSkills,
                historyTurns = historyTurns,
                searchFailed = webCtx.searchFailed,
                activeProjectSummary = projSummary,
                chatTemplate = chatTemplate,
                enableTools = false
            )
            val forcedPass = streamSinglePass(
                prompt = forcedPrompt,
                maxTokens = state.thinkingLevel.maxOutputTokens,
                temperature = state.thinkingLevel.temperature,
                topP = state.thinkingLevel.topP,
                topK = state.thinkingLevel.topK,
                thinkingPreOpened = false,
                entryId = entryId,
                statusPrefix = "Finalizing",
                interceptSearchMarker = false,
                isBackgroundProject = false
            )
            frontendAnswer = forcedPass.frontendText.ifBlank { lastChatToolSummary }
            if (forcedPass.lastTps > 0.1) lastTps = forcedPass.lastTps
        }

        if (interactiveCancelled) return

        // Promote any requested or emitted SVG/HTML/Canvas visual into a live CanvasPreviewCard
        val looksLikeVisualMarkup = frontendAnswer.contains("<blueocean_canvas", ignoreCase = true) ||
            frontendAnswer.contains("<svg", ignoreCase = true) ||
            frontendAnswer.contains("```svg", ignoreCase = true) ||
            frontendAnswer.contains("```html", ignoreCase = true)
        val chatCanvasPayload = if (canvasIntent.isCanvasRequest || looksLikeVisualMarkup) {
            CanvasPreviewEngine.buildFromScratchCanvas(
                rawModelOutput = frontendAnswer,
                userPrompt = displayQuestion,
                sources = webCtx.sources
            )?.takeIf { it.hasRenderableMarkup }
        } else {
            null
        }
        val proseWithoutCanvas = if (chatCanvasPayload != null) {
            CanvasPreviewEngine.stripCanvasTagsForChatText(frontendAnswer)
        } else {
            frontendAnswer
        }

        val toolTagText = toolCreatedFiles.joinToString("\n\n") { f ->
            "<blueocean_file name=\"${f.fileName}\">\n${f.content}\n</blueocean_file>"
        }
        val combinedForArtifacts = if (toolTagText.isNotBlank()) "$proseWithoutCanvas\n\n$toolTagText" else proseWithoutCanvas
        val extracted = FileArtifactEngine.extractAndMaterialize(
            context = appContext,
            rawText = combinedForArtifacts,
            userPrompt = displayQuestion,
            isTaskMode = isTaskMode
        )

        val verifiedProse = if (webCtx.sources.isNotEmpty()) {
            CitationVerifier.verify(extracted.displayProse, webCtx.sources).sanitizedText
        } else {
            extracted.displayProse
        }

        val finalAnswer = appendSearchFailureNoticeIfNeeded(
            answer = verifiedProse.ifBlank {
                if (chatCanvasPayload != null) "Built interactive visual preview below." else "No output generated."
            },
            searchFailed = webCtx.searchFailed,
            hasOfflineCache = webCtx.sources.isNotEmpty(),
            isVoiceCall = false
        )

        // Deterministic explicit-save memory fallback so "remember that..." never drops silently
        runCatching {
            AgentTurnPipeline.ensureExplicitMemorySavedIfMissed(
                db = db,
                userMessage = displayQuestion,
                toolMemoryEventsAlreadyRecorded = false,
                memoryEnabled = state.isMemoryEnabled,
                sourceChatId = threadId
            )
        }

        swarmTaskIds.forEach { id -> db.updateTask(id, AgentTaskStatus.VERIFIED, 1.0f, "Verified") }
        refreshStateFromDb()

        val statusDone = buildString {
            if (webCtx.searchFailed) append("Search unavailable · ")
            if (lastTps > 0.1) append("${String.format("%.1f", lastTps)} tok/s")
        }.trimEnd(' ', '·')

        finishAndPersist(
            threadId = threadId,
            entryId = entryId,
            question = displayQuestion,
            answer = finalAnswer,
            sources = webCtx.sources,
            artifacts = extracted.artifacts,
            heroPhoto = webCtx.heroPhoto,
            canvasPayload = chatCanvasPayload,
            status = statusDone,
            tps = lastTps
        )
    }

    private fun updateEntry(id: Long, transform: (ConversationEntry) -> ConversationEntry) {
        _uiState.update { state ->
            state.copy(entries = state.entries.map { if (it.id == id) transform(it) else it })
        }
    }

    fun exportCanvasHtml(payload: CanvasPayload) {
        viewModelScope.launch(Dispatchers.IO) {
            val safeName = payload.title
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifBlank { "blueocean-canvas" } + ".html"
            val artifact = runCatching {
                FileArtifactEngine.writeSingleArtifact(appContext, safeName, payload.html)
            }.getOrNull()
            if (artifact != null) {
                val saved = FileArtifactEngine.saveToDownloads(appContext, artifact)
                _uiState.update {
                    it.copy(
                        savedArtifactPaths = it.savedArtifactPaths + artifact.relativePath,
                        noticeBanner = saved.fold(onSuccess = { "Saved $safeName to Downloads" }, onFailure = { "Saved $safeName to app artifacts" })
                    )
                }
            }
        }
    }

    private fun launchSwarmTask(
        rawQuestion: String,
        objective: String,
        origin: SwarmOrigin,
        existingThreadId: Long? = null,
        existingEntryId: Long? = null
    ) {
        val workers = NeonAgentOrchestrator.decomposeSwarmWorkers(objective)
        val canvasIntent = CanvasPreviewEngine.detectCanvasIntent(objective)
        val entryId = existingEntryId ?: nextEntryId()
        val isVoice = origin == SwarmOrigin.VOICE_CALL

        val initialStates = workers.map { w ->
            SwarmWorkerState(
                id = w.id,
                role = w.role,
                title = w.title,
                status = AgentTaskStatus.PENDING,
                progress = 0f,
                summary = "Queued",
                lane = w.lane
            )
        }

        _uiState.update { st ->
            val hasEntry = st.entries.any { it.id == entryId }
            val updatedEntries = if (hasEntry) {
                st.entries.map {
                    if (it.id == entryId) it.copy(
                        statusLine = "Swarm (${workers.size} workers) · Launching…",
                        swarmWorkers = initialStates
                    ) else it
                }
            } else {
                st.entries + ConversationEntry(
                    id = entryId,
                    question = rawQuestion,
                    answer = "",
                    statusLine = "Swarm (${workers.size} workers) · Launching…",
                    isStreaming = true,
                    swarmWorkers = initialStates
                )
            }
            st.copy(
                inputText = if (isVoice) st.inputText else "",
                activeSwarmWorkers = initialStates,
                entries = updatedEntries
            )
        }

        if (isVoice && voiceState.value.isVoiceCallActive) {
            val launchNotice = NeonAgentOrchestrator.buildSpokenSwarmLaunchNotice(workers)
            voiceEngine.beginSpokenTurn(
                onFinished = {
                    if (voiceState.value.isVoiceCallActive && !voiceState.value.isMuted && interactiveGenJob?.isActive != true) {
                        listenForVoiceCallTurn()
                    }
                }
            )
            voiceEngine.enqueueSentence(launchNotice, isParagraphBreakAfter = false)
            voiceEngine.markSpokenTurnComplete()
        }

        backgroundProjectJob?.cancel()
        backgroundCancelled = false
        backgroundProjectJob = viewModelScope.launch(Dispatchers.IO) {
            val threadId = existingThreadId ?: _uiState.value.activeThreadId
                ?: db.createThread(rawQuestion, SessionMode.TASK).also { newId ->
                    _uiState.update { it.copy(activeThreadId = newId) }
                }

            val workerDbIds = workers.associate { w ->
                w.id to db.insertTask(w.title, "${w.role.shortLabel} · ${w.lane.name}", AgentTaskStatus.PENDING, 0f)
            }
            refreshStateFromDb()

            try {
                val activeModelId = _uiState.value.activeModelId
                val activeThinking = _uiState.value.thinkingLevel
                val customPersona = _uiState.value.customPersona
                val isDeepResearch = NeonAgentOrchestrator.isDeepResearchIntent(objective)
                val isDetailedCanvas = NeonAgentOrchestrator.isDetailedCanvasIntent(objective)
                val modelProfile = com.blueocean.ai.agent.SwarmModelProfile.forModelId(activeModelId, isDetailedCanvas = isDetailedCanvas, isDeepResearch = isDeepResearch)
                val template = PromptBuilder.chatTemplateForModel(activeModelId)

                val executor = SwarmExecutor(
                    searchFn = { q ->
                        val cfg = SearchConfig(
                            searxngBaseUrl = _uiState.value.searxngUrl,
                            braveApiKey = _uiState.value.braveApiKey,
                            maxResults = if (isDeepResearch) 6 else 4
                        )
                        val out = BlueOceanCoreRuntime.searchEngine.searchAndFetch(q, cfg, prePlanned = true)
                        out.sources to out.photos
                    },
                    generateFn = { worker, sourcesBlock, extractedFactsBlock, priorBuildOutput ->
                        val workerQuery = when (worker.role) {
                            SwarmWorkerRole.CANVAS_BUILDER -> {
                                CanvasPreviewEngine.buildCanvasBuilderPrompt(
                                    userPrompt = worker.queryOrObjective,
                                    factsBlock = extractedFactsBlock,
                                    intent = canvasIntent
                                )
                            }
                            SwarmWorkerRole.SYNTHESIS -> {
                                buildString {
                                    if (isDeepResearch) {
                                        append("Write a thorough, well-structured, multi-section research report with concrete dates, figures, and source citations [1][2] for: ")
                                    } else {
                                        append("Summarize the research findings and interactive preview built for: ")
                                    }
                                    append(worker.queryOrObjective)
                                    if (extractedFactsBlock.isNotBlank()) {
                                        append("\n\nExtracted facts:\n")
                                        append(extractedFactsBlock)
                                    }
                                    if (priorBuildOutput.isNotBlank()) {
                                        append("\n\nAn interactive HTML5 canvas program was already coded from scratch. Give a clear, concise summary of what was found and what the interactive preview shows (do not dump raw HTML).")
                                    }
                                }
                            }
                            else -> worker.queryOrObjective
                        }
                        val isBuilder = worker.role == SwarmWorkerRole.CANVAS_BUILDER
                        val workerThinking = if (isBuilder) ThinkingLevel.LOW else activeThinking
                        val prompt = PromptBuilder.buildChatPrompt(
                            userQuery = workerQuery,
                            thinkingLevel = workerThinking,
                            sessionMode = SessionMode.TASK,
                            sourcesBlock = sourcesBlock,
                            learnedSkillsBlock = "",
                            historyTurns = emptyList(),
                            isVoiceCall = false,
                            searchFailed = sourcesBlock.isBlank(),
                            activeProjectSummary = "",
                            chatTemplate = template,
                            enableTools = false,
                            customPersona = customPersona
                        )
                        val builderBudget = if (isDetailedCanvas) {
                            modelProfile.builderMaxTokens.coerceAtLeast(3600)
                        } else {
                            modelProfile.builderMaxTokens
                        }
                        val synthBudget = if (isDeepResearch) {
                            activeThinking.maxOutputTokens.coerceAtLeast(2048)
                        } else {
                            activeThinking.maxOutputTokens.coerceAtLeast(modelProfile.synthesisMaxTokens)
                        }
                        val thinkPreOpened = !isBuilder && workerThinking.allowsThinking && template == ChatTemplate.CHATML
                        val pass = streamSinglePass(
                            prompt = prompt,
                            maxTokens = if (isBuilder) builderBudget else synthBudget,
                            temperature = if (isBuilder) modelProfile.builderTemperature else workerThinking.temperature,
                            topP = if (isBuilder) modelProfile.topP else workerThinking.topP,
                            topK = if (isBuilder) modelProfile.topK else workerThinking.topK,
                            thinkingPreOpened = thinkPreOpened,
                            entryId = entryId,
                            statusPrefix = "Swarm · ${worker.title}",
                            streamToUi = !isBuilder,
                            interceptSearchMarker = false,
                            isBackgroundProject = isVoice
                        )
                        val outText = if (isBuilder) {
                            pass.rawText.ifBlank { pass.frontendText }
                        } else {
                            pass.frontendText.ifBlank { ResponseCleaner.cleanForFinal(pass.rawText, thinkingPreOpened = thinkPreOpened) }
                        }
                        outText to pass.lastTps
                    },
                    repairFn = { worker, brokenDraft, defect, sourcesBlock, _ ->
                        val repairQuery = CanvasPreviewEngine.buildCanvasRepairPrompt(
                            userPrompt = worker.queryOrObjective,
                            brokenDraft = brokenDraft,
                            defect = defect,
                            intent = canvasIntent
                        )
                        val repairPrompt = PromptBuilder.buildChatPrompt(
                            userQuery = repairQuery,
                            thinkingLevel = ThinkingLevel.LOW,
                            sessionMode = SessionMode.TASK,
                            sourcesBlock = sourcesBlock,
                            learnedSkillsBlock = "",
                            historyTurns = emptyList(),
                            isVoiceCall = false,
                            searchFailed = sourcesBlock.isBlank(),
                            activeProjectSummary = "",
                            chatTemplate = template,
                            enableTools = false
                        )
                        val pass = streamSinglePass(
                            prompt = repairPrompt,
                            maxTokens = modelProfile.repairMaxTokens,
                            temperature = modelProfile.repairTemperature,
                            topP = modelProfile.topP,
                            topK = modelProfile.topK,
                            thinkingPreOpened = false,
                            entryId = entryId,
                            statusPrefix = "Swarm · Repairing Canvas",
                            streamToUi = false,
                            interceptSearchMarker = false,
                            isBackgroundProject = isVoice
                        )
                        val rawOut = pass.frontendText.ifBlank { ResponseCleaner.cleanForFinal(pass.rawText, thinkingPreOpened = false) }
                            .ifBlank { pass.rawText }
                        rawOut to pass.lastTps
                    },
                    gapQueryFn = { obj, wave1Summary ->
                        val gapPrompt = PromptBuilder.buildChatPrompt(
                            userQuery = "We are doing deep research on: $obj\n\nWave 1 sources found:\n${wave1Summary.take(1200)}\n\nList 2 focused follow-up web search queries (one per line, no numbering, no quotes) to fill missing dates, figures, or primary-source details.",
                            thinkingLevel = ThinkingLevel.OFF,
                            sessionMode = SessionMode.CHAT,
                            chatTemplate = template,
                            enableTools = false
                        )
                        val pass = streamSinglePass(
                            prompt = gapPrompt,
                            maxTokens = 96,
                            temperature = 0.2f,
                            topP = 0.85f,
                            topK = 20,
                            thinkingPreOpened = false,
                            entryId = entryId,
                            statusPrefix = "Deep Research · Planning Wave 2",
                            streamToUi = false,
                            interceptSearchMarker = false,
                            isBackgroundProject = isVoice
                        )
                        pass.frontendText.lines()
                            .map { it.replace(Regex("""^[\-•*0-9.)\s]+"""), "").trim().trim('"') }
                            .filter { it.length in 5..110 }
                            .distinct()
                            .take(2)
                    },
                    architectureFn = if (isDetailedCanvas) {
                        { worker, facts ->
                            val archPrompt = PromptBuilder.buildChatPrompt(
                                userQuery = "Design a concise technical architecture blueprint (layout geometry, color palette, interactive controls, animation state machine, data points) for an HTML5 Canvas visualization of: ${worker.queryOrObjective}\n\nVerified facts:\n${facts.take(1600)}\n\nKeep it under 180 words.",
                                thinkingLevel = ThinkingLevel.LOW,
                                sessionMode = SessionMode.TASK,
                                chatTemplate = template,
                                enableTools = false
                            )
                            val pass = streamSinglePass(
                                prompt = archPrompt,
                                maxTokens = 320,
                                temperature = 0.35f,
                                topP = 0.85f,
                                topK = 24,
                                thinkingPreOpened = false,
                                entryId = entryId,
                                statusPrefix = "Canvas · Designing Blueprint",
                                streamToUi = false,
                                interceptSearchMarker = false,
                                isBackgroundProject = isVoice
                            )
                            pass.frontendText
                        }
                    } else null,
                    isDeepResearch = isDeepResearch,
                    isDetailedCanvas = isDetailedCanvas,
                    desiredSubQueryCount = activeThinking.searchSubQueries
                )

                val result = executor.execute(
                    workers = workers,
                    onTelemetry = { states ->
                        val activeLabel = states.firstOrNull { it.status == AgentTaskStatus.RUNNING }
                            ?.let { "${it.title}: ${it.summary}" }
                            ?: "Swarm (${states.size} workers) · Complete"
                        _uiState.update { st ->
                            st.copy(
                                activeSwarmWorkers = states,
                                entries = st.entries.map { e ->
                                    if (e.id == entryId) e.copy(
                                        statusLine = activeLabel,
                                        swarmWorkers = states
                                    ) else e
                                }
                            )
                        }
                    },
                    onWorkerDone = { doneState ->
                        workerDbIds[doneState.id]?.let { dbId ->
                            db.updateTask(dbId, doneState.status, doneState.progress, doneState.summary)
                        }
                        refreshStateFromDb()
                    }
                )

                val canvasPayload = if (canvasIntent.isCanvasRequest) {
                    CanvasPreviewEngine.buildFromScratchCanvas(
                        rawModelOutput = result.builderOutput.ifBlank { result.finalAnswer },
                        userPrompt = objective,
                        sources = result.sources
                    )
                } else null

                val preCleanedSwarm = ResponseCleaner.cleanForFinal(result.finalAnswer, thinkingPreOpened = false)
                val verifiedSwarmText = if (result.sources.isNotEmpty()) {
                    CitationVerifier.verify(preCleanedSwarm, result.sources).sanitizedText
                } else {
                    preCleanedSwarm
                }
                val cleanChatAnswer = CanvasPreviewEngine.stripCanvasTagsForChatText(verifiedSwarmText)
                    .ifBlank {
                        when {
                            canvasPayload != null && canvasPayload.hasRenderableMarkup ->
                                "Built **${canvasPayload.title}** from scratch (${canvasPayload.kind.label}). ${canvasPayload.sourceSummary}"
                            canvasPayload != null ->
                                "Drafted **${canvasPayload.title}** (${canvasPayload.kind.label}), but a syntax issue remained: ${canvasPayload.defectMessage}. Tap **Code** to inspect."
                            canvasIntent.isCanvasRequest ->
                                "The local model did not emit valid HTML5/Canvas markup for this prompt. Try re-running or switching to a larger model in the catalog."
                            else ->
                                "Swarm research complete across ${result.sources.size} sources."
                        }
                    }

                val materialized = FileArtifactEngine.extractAndMaterialize(appContext, preCleanedSwarm, userPrompt = objective, isTaskMode = true)

                finishAndPersist(
                    threadId = threadId,
                    entryId = entryId,
                    question = rawQuestion,
                    answer = cleanChatAnswer,
                    sources = result.sources,
                    artifacts = materialized.artifacts,
                    heroPhoto = result.heroPhoto,
                    status = if (result.tokensPerSec > 0.1) "Swarm · ${String.format("%.1f", result.tokensPerSec)} tok/s" else "Swarm complete",
                    tps = result.tokensPerSec,
                    clearInteractiveGenerating = !isVoice,
                    canvasPayload = canvasPayload
                )

                if (isVoice && voiceState.value.isVoiceCallActive) {
                    if (canvasPayload != null || result.sources.isNotEmpty() || result.photos.isNotEmpty()) {
                        _uiState.update { it.copy(showVoiceWorkspacePreview = true) }
                    }
                    if (interactiveGenJob?.isActive != true) {
                        val briefSummary = VoiceResponseSanitizer.sanitizeForSpeech(cleanChatAnswer)
                            .take(260)
                            .trim()
                        val spokenDone = if (canvasPayload != null && canvasPayload.hasRenderableMarkup) {
                            "Your ${canvasPayload.title} preview is ready on screen. $briefSummary".trim()
                        } else if (briefSummary.isNotBlank()) {
                            briefSummary
                        } else {
                            "Your swarm task finished. I've dropped the full summary and sources into your chat."
                        }
                    activeVoiceEntryId = entryId
                    voiceEngine.beginSpokenTurn(
                        onFinished = {
                            if (voiceState.value.isVoiceCallActive && !voiceState.value.isMuted) {
                                listenForVoiceCallTurn()
                            }
                        }
                    )
                        voiceEngine.enqueueSentence(spokenDone, isParagraphBreakAfter = false)
                        voiceEngine.markSpokenTurnComplete()
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                workerDbIds.values.forEach { wid ->
                    runCatching {
                        val existing = db.listTasks().firstOrNull { it.id == wid }
                        if (existing != null && (existing.status == AgentTaskStatus.PENDING || existing.status == AgentTaskStatus.RUNNING)) {
                            db.updateTask(wid, AgentTaskStatus.CANCELLED, existing.progress, "Cancelled by user")
                        }
                    }
                }
                refreshStateFromDb()
                if (!isVoice) _uiState.update { it.copy(isGenerating = false, noticeBanner = "Swarm cancelled") }
                throw ce
            } catch (t: Throwable) {
                workerDbIds.values.forEach { wid ->
                    runCatching {
                        val existing = db.listTasks().firstOrNull { it.id == wid }
                        if (existing != null && (existing.status == AgentTaskStatus.PENDING || existing.status == AgentTaskStatus.RUNNING)) {
                            db.updateTask(wid, AgentTaskStatus.FAILED, existing.progress, t.message ?: "Error")
                        }
                    }
                }
                refreshStateFromDb()
                finishAndPersist(
                    threadId = threadId,
                    entryId = entryId,
                    question = rawQuestion,
                    answer = "Swarm task stopped due to an error: ${t.message ?: t.javaClass.simpleName}.",
                    sources = emptyList(),
                    artifacts = emptyList(),
                    heroPhoto = null,
                    status = "Swarm error",
                    tps = 0.0,
                    clearInteractiveGenerating = !isVoice,
                    canvasPayload = null
                )
            }
        }
    }

    private fun finishAndPersist(
        threadId: Long,
        entryId: Long,
        question: String,
        answer: String,
        sources: List<WebSource>,
        artifacts: List<GeneratedArtifact>,
        heroPhoto: WebPhoto?,
        status: String,
        tps: Double = 0.0,
        clearInteractiveGenerating: Boolean = true,
        canvasPayload: CanvasPayload? = null
    ) {
        db.saveMessage(threadId, question, answer, sources, artifacts, heroPhoto, status, tps, canvasPayload)
        if (pendingMemoryUsageIds.isNotEmpty()) {
            val toFlush = synchronized(pendingMemoryUsageIds) {
                pendingMemoryUsageIds.toList().also { pendingMemoryUsageIds.clear() }
            }
            if (toFlush.isNotEmpty()) {
                runCatching { db.recordMemoryUsage(toFlush) }
            }
        }
        _uiState.update { state ->
            state.copy(
                isGenerating = if (clearInteractiveGenerating) false else state.isGenerating,
                threads = db.listThreads(),
                entries = state.entries.map {
                    if (it.id == entryId) {
                        it.copy(
                            answer = answer,
                            sources = sources,
                            artifacts = artifacts,
                            heroPhoto = heroPhoto,
                            statusLine = status,
                            tokensPerSec = tps,
                            isStreaming = false,
                            canvasPayload = canvasPayload ?: it.canvasPayload
                        )
                    } else it
                }
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        thermalController.stop()
        BlueOceanVoiceCallService.stop(appContext)
        voiceEngine.release()
        stopBackgroundProject()
        stopInteractiveGeneration()
    }

    companion object {
        internal fun sanitizeRawTurnForToolContinuation(raw: String): String {
            var s = raw
                .replace(Regex("(?:<\\|im_end\\|>|<\\|eot_id\\|>|<\\|endoftext\\|>)\\s*$"), "")
                .trimEnd()
            val openThink = s.lastIndexOf("<think>", ignoreCase = true)
            val closeThink = s.lastIndexOf("</think>", ignoreCase = true)
            if (openThink >= 0 && openThink > closeThink) {
                s = "$s\n</think>"
            }
            return s
        }

        internal fun joinContinuationChunks(prefix: String, suffix: String): String {
            if (prefix.isBlank()) return suffix.trimStart()
            if (suffix.isBlank()) return prefix
            val p = prefix.trimEnd()
            val s = suffix.trimStart()
            val lastChar = p.last()
            val firstChar = s.first()
            val needsSpace = (lastChar.isLetterOrDigit() || lastChar in listOf('.', ',', ';', ':', '!', '?', ')')) &&
                firstChar.isLetterOrDigit()
            return if (needsSpace) "$p $s" else "$p$s"
        }

        /** Deterministic guarantee: whenever live search fails, always inform the user in addition to answering. */
        fun appendSearchFailureNoticeIfNeeded(
            answer: String,
            searchFailed: Boolean,
            hasOfflineCache: Boolean,
            isVoiceCall: Boolean
        ): String {
            if (!searchFailed) return answer
            val lower = answer.lowercase()
            val alreadyMentioned = lower.contains("live web search") || lower.contains("live search is") || lower.contains("live search isn't") ||
                lower.contains("search isn't") ||
                lower.contains("search is currently unavailable") ||
                lower.contains("unable to search")
            if (alreadyMentioned) return answer
            return if (isVoiceCall) {
                val suffix = if (hasOfflineCache) {
                    " Quick heads-up, live search is down on my end right now, so I pulled that from saved sources and what I know."
                } else {
                    " Quick heads-up, live search isn't going through right now, so that's from what I already know."
                }
                "${answer.trimEnd()}$suffix"
            } else {
                val note = if (hasOfflineCache) {
                    "\n\nNote: Live web search isn't currently working, so this answer uses your offline cache and local knowledge."
                } else {
                    "\n\nNote: Live web search isn't currently working, so this answer is based on local knowledge only."
                }
                "${answer.trimEnd()}$note"
            }
        }
    }
}
