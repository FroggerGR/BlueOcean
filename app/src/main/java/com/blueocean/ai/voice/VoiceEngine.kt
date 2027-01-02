package com.blueocean.ai.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.content.ContextCompat
import com.blueocean.ai.engine.VoiceResponseSanitizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

enum class VoiceCallPhase {
    IDLE,               // Call not active
    MUTED,              // Call active, user explicitly muted mic
    LISTENING_STARTING, // Waiting for route settle / onReadyForSpeech
    LISTENING,          // On-device SpeechRecognizer actively capturing user speech
    THINKING,           // Local LLM running; AEC VAD armed so user can interrupt anytime
    SPEAKING            // On-device Kokoro-82M neural TTS speaking; AEC VAD armed for hands-free barge-in
}

data class VoiceUiState(
    val isListening: Boolean = false,
    val isSpeaking: Boolean = false,
    val isVoiceCallActive: Boolean = false,
    val isMuted: Boolean = false,
    val bargeInArmed: Boolean = false,
    val phase: VoiceCallPhase = VoiceCallPhase.IDLE,
    val partialTranscript: String = "",
    val rmsNormalized: Float = 0f,
    val statusText: String = "",
    val selectedVoicePresetId: String = FemaleVoicePresets.DEFAULT_PRESET_ID,
    val selectedVoiceName: String = FemaleVoicePresets.byId(FemaleVoicePresets.DEFAULT_PRESET_ID).displayName,
    val isOfflineNeuralVoiceReady: Boolean = false
)

/**
 * Hands-free audio & barge-in tuning constants tuned for Galaxy S24 Ultra (Android 15 / One UI 7)
 * hardware Acoustic Echo Canceler.
 */
object BargeInConfig {
    const val SAMPLE_RATE_HZ = 16_000
    const val FRAME_SAMPLES = 320                 // 20 ms @ 16 kHz
    const val ROUTE_SETTLE_DELAY_MS = 150L        // setCommunicationDevice -> first SpeechRecognizer
    const val STARTUP_BLANKING_MS = 450L          // Ignore initial TTS onset while AEC converges
    const val NOISE_FLOOR_EMA_ALPHA = 0.08f
    const val MIN_RMS_THRESHOLD_AEC = 0.062f      // Hardware AEC active
    const val MIN_RMS_THRESHOLD_NO_AEC = 0.115f   // Higher safety gate if AEC unavailable
    const val NOISE_FLOOR_MULTIPLIER = 3.2f
    const val MIN_SPEECH_FRAMES = 12              // 200 ms sustained speech rejects coughs/clicks
    const val MAX_FRAME_DROPS = 2                 // Tolerate 40 ms brief syllable dip
    const val HANDOFF_DELAY_MS = 120L             // AudioRecord.release() -> SpeechRecognizer.startListening()
    const val NO_MATCH_REARM_MS = 450L
    const val BUSY_OR_AUDIO_REARM_MS = 300L
    const val HARD_ERROR_BACKOFF_MAX_MS = 2000L
}

/**
 * Pure, unit-testable VAD barge-in state machine:
 * tracks adaptive room/echo noise floor and requires sustained speech frames before confirming barge-in.
 */
class BargeInVadDetector(
    private val minRmsThreshold: Float = BargeInConfig.MIN_RMS_THRESHOLD_AEC,
    private val minSpeechFrames: Int = BargeInConfig.MIN_SPEECH_FRAMES,
    private val maxFrameDrops: Int = BargeInConfig.MAX_FRAME_DROPS
) {
    private var noiseFloor = minRmsThreshold * 0.35f
    private var consecutiveSpeechFrames = 0
    private var dropCount = 0

    fun reset() {
        noiseFloor = minRmsThreshold * 0.35f
        consecutiveSpeechFrames = 0
        dropCount = 0
    }

    /** Processes one 20ms frame RMS in [0f, 1f]. Returns true on confirmed user barge-in. */
    fun processFrame(rms: Float, elapsedSinceStartMs: Long): Boolean {
        if (elapsedSinceStartMs < BargeInConfig.STARTUP_BLANKING_MS) {
            val clamped = rms.coerceAtMost(minRmsThreshold * 0.85f)
            noiseFloor = (noiseFloor * 0.85f + clamped * 0.15f).coerceAtMost(minRmsThreshold * 0.70f)
            return false
        }
        val dynamicThreshold = maxOf(minRmsThreshold, noiseFloor * BargeInConfig.NOISE_FLOOR_MULTIPLIER)
            .coerceAtMost(minRmsThreshold * 2.4f)
        if (rms >= dynamicThreshold) {
            consecutiveSpeechFrames++
            dropCount = 0
            return consecutiveSpeechFrames >= minSpeechFrames
        } else {
            if (consecutiveSpeechFrames > 0) {
                dropCount++
                if (dropCount > maxFrameDrops) {
                    consecutiveSpeechFrames = 0
                    dropCount = 0
                }
            }
            if (rms < dynamicThreshold * 0.9f) {
                noiseFloor = noiseFloor * (1f - BargeInConfig.NOISE_FLOOR_EMA_ALPHA) +
                    rms * BargeInConfig.NOISE_FLOOR_EMA_ALPHA
            }
            return false
        }
    }
}

/**
 * Pure, unit-testable offline female voice selector for temporary local Google TTS fallback
 * (used only while Kokoro-82M finishes its initial startup download). Strictly offline & female-only.
 */
object FemaleVoiceSelector {
    val PREFERRED_LOCAL_FEMALE_KEYS = listOf(
        "en-us-x-tpf-local",
        "en-us-x-iob-local",
        "en-us-x-tpc-local",
        "en-us-x-iog-local",
        "en-us-x-sfg-local"
    )

    val EXCLUDED_MALE_TOKENS = listOf(
        "en-us-x-iom", "en-us-x-iol", "en-us-x-tpd", "male", "_m00", "-m00"
    )

    data class VoiceCandidate(
        val name: String,
        val language: String,
        val country: String,
        val isNetworkRequired: Boolean,
        val isInstalled: Boolean,
        val quality: Int = Voice.QUALITY_NORMAL,
        val latency: Int = Voice.LATENCY_NORMAL,
        val features: Set<String> = emptySet()
    )

    fun pickBestFemaleVoiceName(
        candidates: List<VoiceCandidate>,
        preferNetworkHd: Boolean = false,
        presetNetworkKeys: List<String> = emptyList(),
        presetLocalKeys: List<String> = emptyList()
    ): String? {
        // Strictly offline: never choose a network-required voice
        val installedLocal = candidates.filter { it.isInstalled && !it.isNetworkRequired }
        if (installedLocal.isEmpty()) return null

        val enUs = installedLocal.filter {
            it.language.equals("en", true) && it.country.equals("US", true)
        }.ifEmpty {
            installedLocal.filter { it.language.equals("en", true) }
        }
        if (enUs.isEmpty()) return null

        val orderedKeys = (presetLocalKeys + PREFERRED_LOCAL_FEMALE_KEYS).distinct()
        val byLower = enUs.associateBy { it.name.lowercase(Locale.US) }
        for (preferred in orderedKeys) {
            val hit = byLower[preferred.lowercase(Locale.US)]
            if (hit != null) return hit.name
        }

        val nonMale = enUs.filter { c ->
            val lower = c.name.lowercase(Locale.US)
            EXCLUDED_MALE_TOKENS.none { lower.contains(it) } &&
                c.features.none { it.equals("male", true) }
        }
        if (nonMale.isEmpty()) return null

        val sorted = nonMale.sortedWith(
            compareByDescending<VoiceCandidate> { c ->
                c.features.any { it.contains("female", true) } || c.name.contains("female", true)
            }
                .thenByDescending { it.quality }
                .thenBy { it.latency }
        )
        return sorted.firstOrNull()?.name
    }
}

/**
 * 100% On-Device Native Android 15 (Galaxy S24 Ultra) Voice Engine:
 * - Zero online TTS or cloud STT calls during voice calls
 * - Tier 1: On-Device Kokoro-82M Neural TTS via Sherpa-ONNX (4 distinct natural female voices:
 *   Ava/af_heart, Emma/af_bella, Jenny/af_nova, Aria/af_sky) streamed at full 24 kHz bandwidth
 *   over AudioAttributes.USAGE_ASSISTANT
 * - Tier 2 (temporary offline fallback only while Kokoro downloads): Offline local Google TTS female voice
 * - On-Device SpeechRecognizer (createOnDeviceSpeechRecognizer + EXTRA_PREFER_OFFLINE = true)
 * - Hardware AEC AudioRecord VAD armed during BOTH THINKING and SPEAKING for hands-free barge-in
 */
class VoiceEngine(private val context: Context) {

    companion object {
        private const val TAG = "BlueOceanVoice"
        private const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val kokoroTts = KokoroOfflineTtsClient(context.applicationContext)
    private val ttsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BlueOcean-TTS-Synth").apply { isDaemon = true }
    }
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BlueOcean-TTS-Playback").apply { isDaemon = true }
    }
    private val pausePolicy = DynamicPausePolicy()

    private var audioFocusRequest: AudioFocusRequest? = null
    private var commDeviceListener: Any? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var consecutiveHardErrors = 0
    @Volatile private var activePreset: FemaleVoicePreset = FemaleVoicePresets.byId(FemaleVoicePresets.DEFAULT_PRESET_ID)

    // Call / turn epoch & atomic utterance counters (eliminates stale callback races)
    private val turnLock = Any()
    private val audioRecordLock = Any()
    private val callEpoch = AtomicInteger(0)
    private val turnEpoch = AtomicInteger(0)
    private val activeUtteranceCount = AtomicInteger(0)
    private val turnFinishedDispatched = AtomicBoolean(false)
    private val kokoroFailedForTurn = AtomicBoolean(false)
    @Volatile private var generationCompleteForCall = true
    private var pendingRearm: Runnable? = null

    // Pre-init queue if sentences arrive before async fallback TTS init completes (turn, id, text)
    private val pendingPreInitSentences = ArrayDeque<Triple<Int, String, String>>()

    // Spoken-prefix tracking for conversation truncation on barge-in
    private val utteranceTexts = ConcurrentHashMap<String, String>()
    private val completedSpokenChunks = mutableListOf<String>()
    @Volatile private var currentUtteranceId: String? = null
    @Volatile private var currentUtteranceStartMs: Long = 0L
    @Volatile private var currentUtteranceCharEnd: Int = 0
    @Volatile private var speechRate: Float = 1.02f

    // Full-duplex AudioRecord + hardware AEC barge-in monitor (active during THINKING & SPEAKING)
    private val bargeInRunning = AtomicBoolean(false)
    private val bargeInReleasedAtMs = AtomicLong(0L)
    @Volatile private var activeAudioRecord: AudioRecord? = null

    private var onFinalCallback: ((String) -> Unit)? = null
    private var onPartialCallback: ((String) -> Unit)? = null
    private var onSpeakingFinishedCallback: (() -> Unit)? = null
    private var onBargeInCallback: ((String) -> Unit)? = null

    private val _state = MutableStateFlow(
        VoiceUiState(isOfflineNeuralVoiceReady = kokoroTts.isModelInstalled())
    )
    val state: StateFlow<VoiceUiState> = _state.asStateFlow()

    init {
        initLocalFallbackTts(preferredEngine = GOOGLE_TTS_PACKAGE)
        warmUpKokoroAsync()
    }

    fun isKokoroVoiceReady(): Boolean = kokoroTts.isModelInstalled()

    /** Called after startup Kokoro download completes so the engine activates immediately. */
    fun warmUpKokoroAsync() {
        ttsExecutor.execute {
            val loaded = kokoroTts.ensureLoaded()
            _state.update { it.copy(isOfflineNeuralVoiceReady = loaded || kokoroTts.isModelInstalled()) }
        }
    }

    fun setVoicePreset(preset: FemaleVoicePreset) {
        activePreset = preset
        _state.update {
            it.copy(
                selectedVoicePresetId = preset.id,
                selectedVoiceName = preset.displayName
            )
        }
        if (ttsReady) {
            mainHandler.post { configureOfflineFallbackFemaleVoice() }
        }
    }

    /** Plays a short natural on-device voice sample for [preset] immediately when tapped in Settings. */
    fun previewPreset(preset: FemaleVoicePreset) {
        setVoicePreset(preset)
        beginSpokenTurn(onFinished = null)
        enqueueSentence(preset.previewSample)
        markSpokenTurnComplete()
    }

    private fun initLocalFallbackTts(preferredEngine: String?) {
        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true
                configureOfflineFallbackFemaleVoice()
                attachTtsListener()
                flushPreInitSentences()
            } else if (preferredEngine != null) {
                Log.w(TAG, "Google TTS fallback init failed ($status); trying system default")
                tts = TextToSpeech(context.applicationContext) { fallbackStatus ->
                    if (fallbackStatus == TextToSpeech.SUCCESS) {
                        ttsReady = true
                        configureOfflineFallbackFemaleVoice()
                        attachTtsListener()
                        flushPreInitSentences()
                    }
                }
            }
        }
        tts = if (preferredEngine != null) {
            runCatching { TextToSpeech(context.applicationContext, listener, preferredEngine) }
                .getOrElse { TextToSpeech(context.applicationContext, listener) }
        } else {
            TextToSpeech(context.applicationContext, listener)
        }
    }

    private fun flushPreInitSentences() {
        val items = synchronized(pendingPreInitSentences) {
            val copy = pendingPreInitSentences.toList()
            pendingPreInitSentences.clear()
            copy
        }
        val currentTurn = turnEpoch.get()
        for ((epoch, id, text) in items) {
            if (epoch == currentTurn) {
                speakViaLocalFallbackTts(text, id, epoch)
            }
        }
    }

    private fun configureOfflineFallbackFemaleVoice() {
        val engine = tts ?: return
        val preset = activePreset
        engine.language = Locale.US
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )

        val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val candidates = voices.map { v ->
            val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
            FemaleVoiceSelector.VoiceCandidate(
                name = v.name,
                language = v.locale?.language.orEmpty(),
                country = v.locale?.country.orEmpty(),
                isNetworkRequired = v.isNetworkConnectionRequired,
                isInstalled = !notInstalled,
                quality = v.quality,
                latency = v.latency,
                features = v.features?.toSet().orEmpty()
            )
        }
        val chosenName = FemaleVoiceSelector.pickBestFemaleVoiceName(
            candidates = candidates,
            preferNetworkHd = false,
            presetLocalKeys = preset.googleLocalVoiceKeys
        )
        var verifiedFemale = false
        if (chosenName != null) {
            val target = voices.firstOrNull { it.name == chosenName }
            if (target != null && engine.setVoice(target) == TextToSpeech.SUCCESS) {
                verifiedFemale = true
                Log.i(TAG, "Offline fallback preset ${preset.displayName} -> local voice ${target.name}")
            }
        }
        speechRate = preset.googleSpeechRate
        engine.setSpeechRate(speechRate)
        engine.setPitch(if (verifiedFemale) preset.googlePitch else (preset.googlePitch + 0.05f).coerceAtMost(1.12f))
    }

    private fun attachTtsListener() {
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val id = utteranceId ?: return
                val uttTurn = parseTurnFromUtteranceId(id)
                if (uttTurn != turnEpoch.get()) return
                currentUtteranceId = id
                currentUtteranceStartMs = SystemClock.elapsedRealtime()
                currentUtteranceCharEnd = 0
                _state.update {
                    it.copy(
                        isSpeaking = true,
                        phase = if (it.isVoiceCallActive && !it.isMuted) VoiceCallPhase.SPEAKING else it.phase,
                        statusText = if (it.isVoiceCallActive) "Speaking…" else it.statusText
                    )
                }
                if (_state.value.isVoiceCallActive && !_state.value.isMuted) {
                    startBargeInMonitor()
                }
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                if (utteranceId == currentUtteranceId && end > currentUtteranceCharEnd) {
                    currentUtteranceCharEnd = end
                }
            }

            override fun onDone(utteranceId: String?) {
                val id = utteranceId ?: return
                val uttTurn = parseTurnFromUtteranceId(id)
                val removed = utteranceTexts.remove(id)
                if (removed != null && uttTurn == turnEpoch.get()) {
                    synchronized(completedSpokenChunks) { completedSpokenChunks += removed }
                }
                if (currentUtteranceId == id) {
                    currentUtteranceId = null
                    currentUtteranceCharEnd = 0
                }
                if (removed == null || uttTurn != turnEpoch.get()) return
                onUtteranceCompleted(uttTurn)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleTtsError(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleTtsError(utteranceId)
            }
        })
    }

    private fun handleTtsError(utteranceId: String?) {
        val id = utteranceId ?: return
        val uttTurn = parseTurnFromUtteranceId(id)
        val removed = utteranceTexts.remove(id)
        if (currentUtteranceId == id) currentUtteranceId = null
        if (removed == null || uttTurn != turnEpoch.get()) return
        onUtteranceCompleted(uttTurn)
    }

    private fun dispatchTurnFinishedIfReady(expectedTurn: Int) {
        if (expectedTurn != turnEpoch.get()) return
        if (!turnFinishedDispatched.compareAndSet(false, true)) return
        stopBargeInMonitorAsync()
        _state.update {
            it.copy(
                isSpeaking = false,
                bargeInArmed = false,
                rmsNormalized = 0f,
                phase = if (it.isVoiceCallActive && !it.isMuted) VoiceCallPhase.LISTENING_STARTING else VoiceCallPhase.IDLE
            )
        }
        val cb = onSpeakingFinishedCallback
        if (cb != null && _state.value.isVoiceCallActive && !_state.value.isMuted) {
            scheduleRearm(BargeInConfig.HANDOFF_DELAY_MS) {
                if (_state.value.isVoiceCallActive && !_state.value.isMuted && expectedTurn == turnEpoch.get()) {
                    cb()
                }
            }
        }
    }

    private fun onUtteranceCompleted(expectedTurn: Int) {
        val ready = synchronized(turnLock) {
            if (expectedTurn != turnEpoch.get()) return
            val remaining = (activeUtteranceCount.decrementAndGet()).coerceAtLeast(0)
            activeUtteranceCount.set(remaining)
            remaining == 0 && generationCompleteForCall
        }
        if (ready) {
            dispatchTurnFinishedIfReady(expectedTurn)
        }
    }

    private fun parseTurnFromUtteranceId(id: String): Int =
        id.substringAfter("bo_t", "").substringBefore("_").toIntOrNull() ?: -1

    fun hasRecordAudioPermission(): Boolean = hasRecordPermission()

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private val pendingRearmLock = Any()

    private fun cancelPendingRearm() {
        synchronized(pendingRearmLock) {
            pendingRearm?.let { mainHandler.removeCallbacks(it) }
            pendingRearm = null
        }
    }

    private fun scheduleRearm(delayMs: Long, action: () -> Unit) {
        synchronized(pendingRearmLock) {
            pendingRearm?.let { mainHandler.removeCallbacks(it) }
            val r = object : Runnable {
                override fun run() {
                    synchronized(pendingRearmLock) {
                        if (pendingRearm === this) {
                            pendingRearm = null
                        }
                    }
                    action()
                }
            }
            pendingRearm = r
            mainHandler.postDelayed(r, delayMs)
        }
    }

    private fun acquireAssistantAudioRoute() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { change ->
                        if (change == AudioManager.AUDIOFOCUS_LOSS) {
                            stopSpeaking()
                        } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            val cb = onSpeakingFinishedCallback
                            stopSpeaking()
                            if (cb != null && _state.value.isVoiceCallActive && !_state.value.isMuted) {
                                scheduleRearm(BargeInConfig.HANDOFF_DELAY_MS) {
                                    if (_state.value.isVoiceCallActive && !_state.value.isMuted) {
                                        cb()
                                    }
                                }
                            }
                        }
                    }
                    .build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            }
            // MODE_IN_COMMUNICATION gives Snapdragon hardware AEC the downlink reference for speaker output.
            // Voice Call mode is locked strictly to the built-in speakerphone.
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) {
                    am.setCommunicationDevice(speaker)
                }
                if (commDeviceListener == null) {
                    val listener = AudioManager.OnCommunicationDeviceChangedListener { activeDev ->
                        if (_state.value.isVoiceCallActive &&
                            activeDev?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        ) {
                            runCatching {
                                val spk = am.availableCommunicationDevices.firstOrNull {
                                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                                }
                                if (spk != null) am.setCommunicationDevice(spk)
                            }
                        }
                    }
                    commDeviceListener = listener
                    am.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        }
    }

    private fun releaseAssistantAudioRoute() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                    runCatching { am.removeOnCommunicationDeviceChangedListener(it) }
                }
                commDeviceListener = null
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            }
            am.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
                audioFocusRequest = null
            }
        }
    }

    /** Arms hardware-AEC AudioRecord VAD during THINKING or SPEAKING so user can speak anytime to interrupt. */
    fun armInterruptListeningForThinking() {
        if (!_state.value.isVoiceCallActive || _state.value.isMuted) return
        cancelPendingRearm()
        stopListeningInternal(destroyRecognizer = false)
        _state.update {
            it.copy(
                isListening = false,
                phase = VoiceCallPhase.THINKING,
                statusText = "Thinking…"
            )
        }
        startBargeInMonitor()
    }

    private fun startBargeInMonitor() {
        if (!hasRecordPermission()) return
        if (!_state.value.isVoiceCallActive || _state.value.isMuted) return
        if (!bargeInRunning.compareAndSet(false, true)) return

        val epoch = callEpoch.get()
        val myTurn = turnEpoch.get()
        Thread({
            var record: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    BargeInConfig.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(BargeInConfig.FRAME_SAMPLES * 4)

                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    BargeInConfig.SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord failed to initialize for barge-in")
                    return@Thread
                }
                synchronized(audioRecordLock) {
                    if (!bargeInRunning.get() || epoch != callEpoch.get() || myTurn != turnEpoch.get()) {
                        return@Thread
                    }
                    activeAudioRecord = record
                }

                val sessionId = record.audioSessionId
                var aecAttached = false
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply {
                        enabled = true
                        aecAttached = true
                    }
                }
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }

                val vad = BargeInVadDetector(
                    minRmsThreshold = if (aecAttached) {
                        BargeInConfig.MIN_RMS_THRESHOLD_AEC
                    } else {
                        BargeInConfig.MIN_RMS_THRESHOLD_NO_AEC
                    }
                )
                val pcm = ShortArray(BargeInConfig.FRAME_SAMPLES)
                val startMs = SystemClock.elapsedRealtime()

                val activeRec = record
                activeRec.startRecording()
                _state.update { it.copy(bargeInArmed = true) }

                while (bargeInRunning.get() && epoch == callEpoch.get() && myTurn == turnEpoch.get()) {
                    val phase = _state.value.phase
                    if (phase != VoiceCallPhase.SPEAKING && phase != VoiceCallPhase.THINKING) break
                    val read = activeRec.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val s = pcm[i] / 32768.0
                            sumSq += s * s
                        }
                        val rms = sqrt(sumSq / read).toFloat()
                        val elapsed = SystemClock.elapsedRealtime() - startMs
                        if (vad.processFrame(rms, elapsed)) {
                            // Confirmed hands-free user voice barge-in!
                            bargeInRunning.set(false)
                            val spokenSoFar = captureSpokenPrefix()
                            synchronized(turnLock) {
                                turnEpoch.incrementAndGet()
                                turnFinishedDispatched.set(true)
                                activeUtteranceCount.set(0)
                                generationCompleteForCall = true
                                utteranceTexts.clear()
                            }
                            kokoroTts.stopPlayback()
                            synchronized(audioRecordLock) {
                                if (activeAudioRecord === activeRec) activeAudioRecord = null
                            }
                            runCatching { activeRec.stop() }
                            runCatching { aec?.release() }
                            runCatching { ns?.release() }
                            runCatching { activeRec.release() }
                            record = null; aec = null; ns = null
                            bargeInReleasedAtMs.set(SystemClock.elapsedRealtime())

                            _state.update {
                                it.copy(
                                    isSpeaking = false,
                                    bargeInArmed = false,
                                    rmsNormalized = 0f,
                                    phase = VoiceCallPhase.LISTENING_STARTING,
                                    statusText = "Listening…"
                                )
                            }
                            mainHandler.post {
                                runCatching { tts?.stop() }
                            }
                            scheduleRearm(BargeInConfig.HANDOFF_DELAY_MS) {
                                if (epoch == callEpoch.get() && _state.value.isVoiceCallActive && !_state.value.isMuted) {
                                    onBargeInCallback?.invoke(spokenSoFar)
                                }
                            }
                            return@Thread
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Barge-in monitor stopped: ${t.message}")
            } finally {
                bargeInRunning.set(false)
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                val rec = record
                synchronized(audioRecordLock) {
                    if (activeAudioRecord === rec) activeAudioRecord = null
                }
                runCatching {
                    if (rec?.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
                    rec?.release()
                }
                bargeInReleasedAtMs.set(SystemClock.elapsedRealtime())
                _state.update { it.copy(bargeInArmed = false) }
            }
        }, "BlueOcean-BargeInVAD").start()
    }

    /** Non-blocking async stop so we never stall main or TTS Binder threads. */
    private fun stopBargeInMonitorAsync() {
        val wasRunning = bargeInRunning.getAndSet(false)
        val rec = synchronized(audioRecordLock) {
            activeAudioRecord?.also { runCatching { it.stop() } }
        }
        if (wasRunning || rec != null) {
            // Stamp now so startListening() always observes HANDOFF_DELAY_MS while the VAD thread releases AudioRecord
            bargeInReleasedAtMs.set(SystemClock.elapsedRealtime())
        }
        _state.update { it.copy(bargeInArmed = false) }
    }

    private fun captureSpokenPrefix(): String {
        val done = synchronized(completedSpokenChunks) { completedSpokenChunks.joinToString(" ") }
        val curId = currentUtteranceId
        val curText = if (curId != null) utteranceTexts[curId].orEmpty() else ""
        val partialCurrent = if (curText.isNotBlank()) {
            val endIdx = if (currentUtteranceCharEnd > 0) {
                currentUtteranceCharEnd.coerceAtMost(curText.length)
            } else {
                val elapsedSec = ((SystemClock.elapsedRealtime() - currentUtteranceStartMs).coerceAtLeast(0L)) / 1000f
                val estChars = (elapsedSec * 15.5f * speechRate).toInt().coerceIn(0, curText.length)
                curText.take(estChars).substringBeforeLast(' ', curText.take(estChars)).length
            }
            curText.take(endIdx).trim()
        } else ""
        return listOf(done, partialCurrent).filter { it.isNotBlank() }.joinToString(" ").trim()
    }

    fun setVoiceCallActive(
        active: Boolean,
        onBargeIn: ((spokenPrefix: String) -> Unit)? = null
    ) {
        callEpoch.incrementAndGet()
        turnEpoch.incrementAndGet()
        cancelPendingRearm()
        onBargeInCallback = if (active) onBargeIn else null
        consecutiveHardErrors = 0
        if (active) {
            warmUpKokoroAsync()
            acquireAssistantAudioRoute()
            muteSttChimes()
            _state.update {
                it.copy(
                    isVoiceCallActive = true,
                    isMuted = false,
                    phase = VoiceCallPhase.LISTENING_STARTING,
                    partialTranscript = "",
                    statusText = "Listening…"
                )
            }
        } else {
            stopBargeInMonitorAsync()
            stopListeningInternal(destroyRecognizer = true)
            stopSpeaking()
            restoreSttChimes()
            releaseAssistantAudioRoute()
            _state.update {
                it.copy(
                    isVoiceCallActive = false,
                    isMuted = false,
                    isListening = false,
                    isSpeaking = false,
                    bargeInArmed = false,
                    phase = VoiceCallPhase.IDLE,
                    partialTranscript = "",
                    rmsNormalized = 0f,
                    statusText = ""
                )
            }
        }
    }

    private val mutedChimeStreams = mutableSetOf<Int>()

    /** Mutes notification/system streams so SpeechRecognizer stops beeping between conversational turns. */
    private fun muteSttChimes() {
        val am = audioManager ?: return
        synchronized(mutedChimeStreams) {
            for (stream in listOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)) {
                if (stream !in mutedChimeStreams) {
                    runCatching {
                        if (!am.isStreamMute(stream)) {
                            am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                            mutedChimeStreams += stream
                        }
                    }
                }
            }
        }
    }

    private fun restoreSttChimes() {
        val am = audioManager ?: return
        synchronized(mutedChimeStreams) {
            for (stream in mutedChimeStreams) {
                runCatching {
                    am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                }
            }
            mutedChimeStreams.clear()
        }
    }

    fun toggleMute(): Boolean {
        val nextMuted = !_state.value.isMuted
        cancelPendingRearm()
        if (nextMuted) {
            // Mic-only mute: stop user mic/barge-in capture, NEVER interrupt AI TTS playback
            stopBargeInMonitorAsync()
            stopListeningInternal(destroyRecognizer = false)
            _state.update {
                it.copy(
                    isMuted = true,
                    isListening = false,
                    bargeInArmed = false,
                    rmsNormalized = 0f,
                    phase = if (it.isSpeaking) VoiceCallPhase.SPEAKING else VoiceCallPhase.MUTED,
                    statusText = if (it.isSpeaking) "Speaking · Mic muted" else "Mic muted"
                )
            }
        } else {
            _state.update {
                it.copy(
                    isMuted = false,
                    phase = if (it.isSpeaking) VoiceCallPhase.SPEAKING else VoiceCallPhase.LISTENING_STARTING,
                    statusText = if (it.isSpeaking) "Speaking…" else "Listening…"
                )
            }
            if (_state.value.isSpeaking) {
                startBargeInMonitor()
            } else if (_state.value.isVoiceCallActive) {
                val cb = onFinalCallback
                if (cb != null) {
                    scheduleRearm(100L) {
                        if (_state.value.isVoiceCallActive && !_state.value.isMuted) {
                            startListeningInternal(cb, onPartialCallback, continuousForCall = true, forceRecreate = false)
                        }
                    }
                }
            }
        }
        return nextMuted
    }

    /** Starts 100% on-device listening (for dictation or live voice calls). */
    fun startListening(
        onFinal: (String) -> Unit,
        onPartial: ((String) -> Unit)? = null,
        continuousForCall: Boolean = false,
        initialRouteSettle: Boolean = false
    ) {
        if (!hasRecordPermission()) {
            _state.update { it.copy(statusText = "Microphone permission required") }
            return
        }
        if (continuousForCall && _state.value.isMuted) return

        onFinalCallback = onFinal
        onPartialCallback = onPartial
        cancelPendingRearm()
        stopBargeInMonitorAsync()

        val sinceRelease = SystemClock.elapsedRealtime() - bargeInReleasedAtMs.get()
        val delayMs = when {
            initialRouteSettle -> BargeInConfig.ROUTE_SETTLE_DELAY_MS
            sinceRelease in 0 until BargeInConfig.HANDOFF_DELAY_MS -> BargeInConfig.HANDOFF_DELAY_MS - sinceRelease
            else -> 0L
        }

        _state.update {
            it.copy(
                phase = if (continuousForCall) VoiceCallPhase.LISTENING_STARTING else it.phase,
                partialTranscript = "",
                statusText = "Listening…"
            )
        }

        if (delayMs > 0L) {
            val epoch = callEpoch.get()
            scheduleRearm(delayMs) {
                if (!continuousForCall || (epoch == callEpoch.get() && _state.value.isVoiceCallActive && !_state.value.isMuted)) {
                    startListeningInternal(onFinal, onPartial, continuousForCall, forceRecreate = false)
                }
            }
        } else {
            mainHandler.post {
                startListeningInternal(onFinal, onPartial, continuousForCall, forceRecreate = false)
            }
        }
    }

    private fun createOfflineSpeechRecognizer(): SpeechRecognizer? {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appCtx)
        ) {
            return runCatching { SpeechRecognizer.createOnDeviceSpeechRecognizer(appCtx) }
                .getOrNull()
        }
        if (SpeechRecognizer.isRecognitionAvailable(appCtx)) {
            return SpeechRecognizer.createSpeechRecognizer(appCtx)
        }
        return null
    }

    private fun startListeningInternal(
        onFinal: (String) -> Unit,
        onPartial: ((String) -> Unit)?,
        continuousForCall: Boolean,
        forceRecreate: Boolean
    ) {
        if (continuousForCall && (!_state.value.isVoiceCallActive || _state.value.isMuted)) return

        val epoch = callEpoch.get()
        if (forceRecreate || speechRecognizer == null) {
            destroyRecognizerOnMain()
            speechRecognizer = createOfflineSpeechRecognizer()
        } else {
            runCatching { speechRecognizer?.cancel() }
        }

        val recognizer = speechRecognizer
        if (recognizer == null) {
            _state.update { it.copy(isListening = false, statusText = "On-device speech recognition unavailable") }
            return
        }

        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (continuousForCall && epoch != callEpoch.get()) return
                consecutiveHardErrors = 0
                _state.update {
                    it.copy(
                        isListening = true,
                        phase = if (continuousForCall) VoiceCallPhase.LISTENING else it.phase,
                        statusText = "Listening…"
                    )
                }
            }

            override fun onBeginningOfSpeech() {}

            override fun onRmsChanged(rmsdB: Float) {
                if (continuousForCall && epoch != callEpoch.get()) return
                val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                _state.update { it.copy(rmsNormalized = norm) }
            }

            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                _state.update { it.copy(rmsNormalized = 0f) }
            }

            override fun onError(error: Int) {
                if (continuousForCall && (epoch != callEpoch.get() || !_state.value.isVoiceCallActive || _state.value.isMuted)) {
                    return
                }
                _state.update { it.copy(isListening = false, rmsNormalized = 0f, partialTranscript = "") }

                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    _state.update { it.copy(statusText = "Microphone permission required") }
                    return
                }

                if (continuousForCall && _state.value.isVoiceCallActive && !_state.value.isMuted) {
                    val needsRecreate = error == SpeechRecognizer.ERROR_AUDIO ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                    val delay = when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveHardErrors = 0
                            BargeInConfig.NO_MATCH_REARM_MS
                        }
                        SpeechRecognizer.ERROR_AUDIO,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            consecutiveHardErrors = (consecutiveHardErrors + 1).coerceAtMost(4)
                            BargeInConfig.BUSY_OR_AUDIO_REARM_MS
                        }
                        else -> {
                            consecutiveHardErrors = (consecutiveHardErrors + 1).coerceAtMost(4)
                            (350L shl (consecutiveHardErrors - 1)).coerceAtMost(BargeInConfig.HARD_ERROR_BACKOFF_MAX_MS)
                        }
                    }
                    _state.update { it.copy(phase = VoiceCallPhase.LISTENING_STARTING, statusText = "Listening…") }
                    scheduleRearm(delay) {
                        if (epoch == callEpoch.get() && _state.value.isVoiceCallActive && !_state.value.isMuted && !_state.value.isSpeaking) {
                            startListeningInternal(onFinal, onPartial, continuousForCall = true, forceRecreate = needsRecreate)
                        }
                    }
                } else {
                    _state.update { it.copy(statusText = "") }
                }
            }

            override fun onResults(results: Bundle?) {
                if (continuousForCall && epoch != callEpoch.get()) return
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                _state.update { it.copy(isListening = false, rmsNormalized = 0f, partialTranscript = "") }
                if (text.isNotBlank()) {
                    // Transition straight to THINKING without opening the barge-in mic before beginSpokenTurn()
                    if (continuousForCall) {
                        _state.update { it.copy(phase = VoiceCallPhase.THINKING, statusText = "Thinking…") }
                    }
                    onFinal(text)
                } else if (continuousForCall && _state.value.isVoiceCallActive && !_state.value.isMuted) {
                    scheduleRearm(BargeInConfig.NO_MATCH_REARM_MS) {
                        if (epoch == callEpoch.get() && _state.value.isVoiceCallActive && !_state.value.isMuted && !_state.value.isSpeaking) {
                            startListeningInternal(onFinal, onPartial, continuousForCall = true, forceRecreate = false)
                        }
                    }
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (continuousForCall && epoch != callEpoch.get()) return
                val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotBlank()) {
                    _state.update { it.copy(partialTranscript = partial) }
                    onPartial?.invoke(partial)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        // Strictly offline STT intent — zero cloud speech requests
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            if (continuousForCall) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 650L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
            }
        }

        runCatching {
            recognizer.startListening(intent)
        }.onFailure { err ->
            Log.w(TAG, "startListening failed: ${err.message}")
            if (continuousForCall && _state.value.isVoiceCallActive && !_state.value.isMuted) {
                consecutiveHardErrors = (consecutiveHardErrors + 1).coerceAtMost(4)
                val delay = (350L shl (consecutiveHardErrors - 1)).coerceAtMost(BargeInConfig.HARD_ERROR_BACKOFF_MAX_MS)
                scheduleRearm(delay) {
                    if (epoch == callEpoch.get() && _state.value.isVoiceCallActive && !_state.value.isMuted && !_state.value.isSpeaking) {
                        startListeningInternal(onFinal, onPartial, continuousForCall = true, forceRecreate = true)
                    }
                }
            } else {
                _state.update { it.copy(isListening = false, statusText = "Voice input unavailable") }
            }
        }
    }

    private fun destroyRecognizerOnMain() {
        runCatching { speechRecognizer?.cancel() }
        runCatching { speechRecognizer?.destroy() }
        speechRecognizer = null
    }

    private fun stopListeningInternal(destroyRecognizer: Boolean) {
        mainHandler.post {
            if (destroyRecognizer) {
                destroyRecognizerOnMain()
            } else {
                runCatching { speechRecognizer?.cancel() }
            }
        }
        _state.update { it.copy(isListening = false, rmsNormalized = 0f, partialTranscript = "") }
    }

    fun stopListening() {
        cancelPendingRearm()
        stopListeningInternal(destroyRecognizer = false)
    }

    fun beginSpokenTurn(onFinished: (() -> Unit)? = null) {
        synchronized(turnLock) {
            turnEpoch.incrementAndGet()
            turnFinishedDispatched.set(false)
            kokoroFailedForTurn.set(false)
            onSpeakingFinishedCallback = onFinished
            generationCompleteForCall = false
            activeUtteranceCount.set(0)
            utteranceTexts.clear()
        }
        cancelPendingRearm()
        synchronized(completedSpokenChunks) { completedSpokenChunks.clear() }
        currentUtteranceId = null
        currentUtteranceCharEnd = 0
        kokoroTts.stopPlayback()
        mainHandler.post { runCatching { tts?.stop() } }
    }

    /**
     * Speaks [sentence] serialized on [ttsExecutor] using 100% on-device synthesis:
     * Tier 1: On-Device Kokoro-82M neural female voice (Ava/Emma/Jenny/Aria)
     * Tier 2: Offline local Google TTS female voice (only while Kokoro downloads on first boot)
     */
    fun enqueueSentence(sentence: String, isParagraphBreakAfter: Boolean = false) {
        val scrubbed = com.blueocean.ai.engine.ResponseCleaner.cleanForSpeech(sentence)
        if (scrubbed.isBlank()) return
        val chunks = KokoroTextNormalizer.splitLongUtterance(scrubbed)
        if (chunks.isEmpty()) return
        if (chunks.size > 1) {
            chunks.forEachIndexed { idx, chunk ->
                enqueueNormalizedChunk(chunk, isParagraphBreakAfter = isParagraphBreakAfter && idx == chunks.lastIndex)
            }
            return
        }
        enqueueNormalizedChunk(chunks.first(), isParagraphBreakAfter)
    }

    private fun enqueueNormalizedChunk(clean: String, isParagraphBreakAfter: Boolean) {
        if (clean.isBlank()) return

        val preset = activePreset
        val (myTurn, id) = synchronized(turnLock) {
            val t = turnEpoch.get()
            val uid = "bo_t${t}_${System.nanoTime()}"
            utteranceTexts[uid] = clean
            activeUtteranceCount.incrementAndGet()
            t to uid
        }
        val pauseAfterMs = pausePolicy.nextPauseMs(
            completedSentence = clean,
            nextSentence = null,
            isParagraphBreak = isParagraphBreakAfter
        )

        ttsExecutor.execute {
            if (myTurn != turnEpoch.get()) {
                utteranceTexts.remove(id)
                return@execute
            }

            if (!kokoroFailedForTurn.get() && kokoroTts.isModelInstalled()) {
                val myPlayEpoch = kokoroTts.currentPlaybackEpoch()
                val synth = kokoroTts.synthesizePcm(
                    text = clean,
                    speakerId = preset.kokoroSpeakerId,
                    speed = preset.kokoroSpeed,
                    externalCancelled = { myTurn != turnEpoch.get() }
                )
                if (myTurn != turnEpoch.get()) {
                    utteranceTexts.remove(id)
                    return@execute
                }
                if (synth != null) {
                    playbackExecutor.execute {
                        if (myTurn != turnEpoch.get()) {
                            utteranceTexts.remove(id)
                            return@execute
                        }
                        val played = kokoroTts.writePcmBlocking(
                            utterance = synth,
                            pauseAfterMs = pauseAfterMs,
                            myPlaybackEpoch = myPlayEpoch,
                            onPlaybackStarted = {
                                if (myTurn == turnEpoch.get()) {
                                    currentUtteranceId = id
                                    currentUtteranceStartMs = SystemClock.elapsedRealtime()
                                    currentUtteranceCharEnd = 0
                                    _state.update {
                                        it.copy(
                                            isSpeaking = true,
                                            isOfflineNeuralVoiceReady = true,
                                            selectedVoiceName = preset.displayName,
                                            phase = if (it.isVoiceCallActive) VoiceCallPhase.SPEAKING else it.phase,
                                            statusText = if (it.isVoiceCallActive) {
                                                if (it.isMuted) "Speaking · Mic muted" else "Speaking…"
                                            } else it.statusText
                                        )
                                    }
                                    if (_state.value.isVoiceCallActive && !_state.value.isMuted) {
                                        startBargeInMonitor()
                                    }
                                }
                            },
                            externalCancelled = { myTurn != turnEpoch.get() }
                        )
                        if (myTurn != turnEpoch.get()) {
                            utteranceTexts.remove(id)
                            return@execute
                        }
                        if (played) {
                            utteranceTexts.remove(id)?.let { t ->
                                synchronized(completedSpokenChunks) { completedSpokenChunks += t }
                            }
                            if (currentUtteranceId == id) currentUtteranceId = null
                            val shouldDrain = synchronized(turnLock) {
                                generationCompleteForCall && activeUtteranceCount.get() <= 1
                            }
                            if (shouldDrain) {
                                kokoroTts.awaitDrain(
                                    myPlaybackEpoch = myPlayEpoch,
                                    maxWaitMs = 900L,
                                    externalCancelled = { myTurn != turnEpoch.get() }
                                )
                            }
                            onUtteranceCompleted(myTurn)
                        } else {
                            kokoroFailedForTurn.set(true)
                            speakViaLocalFallbackTts(clean, id, myTurn)
                        }
                    }
                    return@execute
                } else {
                    kokoroFailedForTurn.set(true)
                }
            }

            speakViaLocalFallbackTts(clean, id, myTurn)
        }
    }

    private fun speakViaLocalFallbackTts(clean: String, id: String, myTurn: Int) {
        if (!ttsReady) {
            synchronized(pendingPreInitSentences) {
                pendingPreInitSentences.addLast(Triple(myTurn, id, clean))
            }
            return
        }
        mainHandler.post {
            if (myTurn != turnEpoch.get()) {
                utteranceTexts.remove(id)
                return@post
            }
            val result = tts?.speak(clean, TextToSpeech.QUEUE_ADD, null, id) ?: TextToSpeech.ERROR
            if (result != TextToSpeech.SUCCESS) {
                Log.w(TAG, "Fallback TTS speak() returned error ($result)")
                if (utteranceTexts.remove(id) != null) {
                    onUtteranceCompleted(myTurn)
                }
            }
        }
    }

    fun markSpokenTurnComplete() {
        val (myTurn, ready) = synchronized(turnLock) {
            val t = turnEpoch.get()
            generationCompleteForCall = true
            t to (activeUtteranceCount.get() == 0)
        }
        if (ready) {
            dispatchTurnFinishedIfReady(myTurn)
        }
    }

    fun stopSpeaking() {
        synchronized(turnLock) {
            turnEpoch.incrementAndGet()
            turnFinishedDispatched.set(true)
            activeUtteranceCount.set(0)
            generationCompleteForCall = true
            utteranceTexts.clear()
        }
        stopBargeInMonitorAsync()
        kokoroTts.stopPlayback()
        currentUtteranceId = null
        mainHandler.post { runCatching { tts?.stop() } }
        _state.update { it.copy(isSpeaking = false, bargeInArmed = false) }
    }

    fun release() {
        callEpoch.incrementAndGet()
        turnEpoch.incrementAndGet()
        cancelPendingRearm()
        stopBargeInMonitorAsync()
        kokoroTts.release()
        restoreSttChimes()
        releaseAssistantAudioRoute()
        mainHandler.post {
            destroyRecognizerOnMain()
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
        }
        runCatching { ttsExecutor.shutdownNow()
        runCatching { playbackExecutor.shutdownNow() } }
    }
}
