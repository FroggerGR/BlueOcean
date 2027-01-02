package com.blueocean.ai.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

data class SynthesizedUtterance(
    val pcm16: ShortArray,
    val sampleRate: Int,
    val frameCount: Int
)

/**
 * 100% On-Device Neural TTS client powered by Kokoro-82M v1.0 (int8) via Sherpa-ONNX.
 * - Supports pipelined synthesis (synthesizePcm on synth thread while writePcmBlocking plays on playback thread)
 * - Uses a ~1.2s persistent AudioTrack ring buffer to eliminate underruns/choppiness
 * - Supports dynamic inter-sentence silence strictly bounded to [200ms, 900ms]
 * - Drains AudioTrack playback head before turn completion so final syllables are never clipped
 */
class KokoroOfflineTtsClient(private val context: Context) {

    companion object {
        private const val TAG = "BlueOceanKokoroTTS"
        private const val DEFAULT_SAMPLE_RATE = 24_000
        private const val NUM_THREADS = 2
        private const val TARGET_BUFFER_SECONDS = 0.38f
        private const val WRITE_CHUNK_FRAMES = 1024
    }

    private val installer = KokoroModelInstaller(context)
    private val initLock = Any()
    private val inferenceLock = ReentrantReadWriteLock()
    private val trackLock = Any()
    @Volatile private var offlineTts: OfflineTts? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeTrackSampleRate: Int = 0
    @Volatile private var totalFramesSubmitted: Long = 0L
    private val playbackEpoch = AtomicInteger(0)

    fun isModelInstalled(): Boolean = installer.isInstalled()

    fun isLoaded(): Boolean = offlineTts != null

    fun currentPlaybackEpoch(): Int = playbackEpoch.get()

    fun ensureLoaded(): Boolean {
        if (offlineTts != null) return true
        if (!installer.isInstalled()) return false
        synchronized(initLock) {
            if (offlineTts != null) return true
            if (!installer.isInstalled()) return false
            val dir = installer.modelDir()
            return runCatching {
                val kokoroConfig = OfflineTtsKokoroModelConfig(
                    model = File(dir, "model.int8.onnx").absolutePath,
                    voices = File(dir, "voices.bin").absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = "",
                    lexicon = File(dir, "lexicon-us-en.txt").absolutePath,
                    lang = "en",
                    dictDir = "",
                    lengthScale = 1.0f
                )
                val modelConfig = OfflineTtsModelConfig(
                    kokoro = kokoroConfig,
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu"
                )
                val config = OfflineTtsConfig(
                    model = modelConfig,
                    maxNumSentences = 1,
                    silenceScale = 0.45f
                )
                val engine = OfflineTts(assetManager = null, config = config)
                offlineTts = engine
                Log.i(TAG, "Kokoro-82M loaded on-device: ${engine.sampleRate()} Hz, ${engine.numSpeakers()} speakers")
                true
            }.onFailure { err ->
                Log.e(TAG, "Failed to initialize Kokoro-82M OfflineTts: ${err.message}", err)
            }.getOrDefault(false)
        }
    }

    @Volatile
    private var playbackBaseHeadFrames: Long = 0L

    private fun obtainOrCreateTrack(sampleRate: Int): AudioTrack? {
        synchronized(trackLock) {
            val existing = activeTrack
            if (existing != null &&
                existing.state == AudioTrack.STATE_INITIALIZED &&
                activeTrackSampleRate == sampleRate
            ) {
                val playing = existing.playState == AudioTrack.PLAYSTATE_PLAYING ||
                    (runCatching { existing.play() }.isSuccess &&
                        existing.playState == AudioTrack.PLAYSTATE_PLAYING)
                if (playing) return existing
            }
            runCatching { existing?.release() }
            activeTrack = null
            activeTrackSampleRate = 0
            playbackBaseHeadFrames = 0L
            totalFramesSubmitted = 0L

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(sampleRate)
            val targetBytes = maxOf(minBuf * 4, (sampleRate * 2 * TARGET_BUFFER_SECONDS).toInt())

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(targetBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                runCatching { track.release() }
                Log.w(TAG, "AudioTrack failed to initialize for Kokoro playback")
                return null
            }
            track.play()
            activeTrack = track
            activeTrackSampleRate = sampleRate
            playbackBaseHeadFrames = 0L
            totalFramesSubmitted = 0L
            return track
        }
    }

    private fun releaseTrack() {
        synchronized(trackLock) {
            val track = activeTrack
            activeTrack = null
            activeTrackSampleRate = 0
            playbackBaseHeadFrames = 0L
            totalFramesSubmitted = 0L
            runCatching {
                track?.pause()
                track?.flush()
                track?.stop()
                track?.release()
            }
        }
    }

    fun stopPlayback() {
        playbackEpoch.incrementAndGet()
        synchronized(trackLock) {
            val track = activeTrack
            totalFramesSubmitted = 0L
            if (track != null) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                    }
                    track.stop()
                }
                playbackBaseHeadFrames = runCatching {
                    track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                }.getOrDefault(0L)
            } else {
                playbackBaseHeadFrames = 0L
            }
        }
    }

    /** Synthesizes [text] into PCM16 on the synth thread so sentence N+1 can pre-synthesize during sentence N playback. */
    fun synthesizePcm(
        text: String,
        speakerId: Int,
        speed: Float,
        externalCancelled: () -> Boolean = { false }
    ): SynthesizedUtterance? = inferenceLock.read {
        if (!ensureLoaded()) return@read null
        val engine = offlineTts ?: return@read null
        if (externalCancelled()) return@read null

        val sampleRate = runCatching { engine.sampleRate() }.getOrDefault(DEFAULT_SAMPLE_RATE)
            .takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
        val chunks = mutableListOf<ShortArray>()
        var totalSamples = 0

        try {
            engine.generateWithCallback(
                text = text,
                sid = speakerId,
                speed = speed.coerceIn(0.80f, 1.35f)
            ) { samples ->
                if (externalCancelled()) return@generateWithCallback 0
                if (samples.isEmpty()) return@generateWithCallback 1
                val pcm = floatToPcm16(samples)
                chunks += pcm
                totalSamples += pcm.size
                if (externalCancelled()) 0 else 1
            }
            if (externalCancelled() || totalSamples == 0) return@read null
            val merged = ShortArray(totalSamples)
            var offset = 0
            for (c in chunks) {
                System.arraycopy(c, 0, merged, offset, c.size)
                offset += c.size
            }
            applyEdgeFade(merged)
            SynthesizedUtterance(merged, sampleRate, totalSamples)
        } catch (t: Throwable) {
            Log.e(TAG, "Kokoro synth error: ${t.message}", t)
            null
        }
    }

    /** Writes pre-synthesized PCM to the persistent AudioTrack + optional dynamic silence pad [200..900ms]. */
    fun writePcmBlocking(
        utterance: SynthesizedUtterance,
        pauseAfterMs: Long,
        myPlaybackEpoch: Int,
        onPlaybackStarted: () -> Unit,
        externalCancelled: () -> Boolean = { false }
    ): Boolean {
        val track = obtainOrCreateTrack(utterance.sampleRate) ?: return false
        if (myPlaybackEpoch != playbackEpoch.get() || externalCancelled()) return true

        onPlaybackStarted()
        var offset = 0
        while (offset < utterance.pcm16.size) {
            if (myPlaybackEpoch != playbackEpoch.get() || externalCancelled()) {
                runCatching { track.pause(); track.flush() }
                return true
            }
            val len = minOf(WRITE_CHUNK_FRAMES, utterance.pcm16.size - offset)
            val written = track.write(utterance.pcm16, offset, len, AudioTrack.WRITE_BLOCKING)
            if (written < 0) {
                if (myPlaybackEpoch == playbackEpoch.get() && !externalCancelled()) {
                    Log.w(TAG, "AudioTrack.write failed with code $written — releasing track")
                    releaseTrack()
                    return false
                }
                return true
            }
            offset += written
            synchronized(trackLock) { totalFramesSubmitted += written }
        }

        if (pauseAfterMs > 0L && myPlaybackEpoch == playbackEpoch.get() && !externalCancelled()) {
            val clampedMs = pauseAfterMs.coerceIn(DynamicPausePolicy.MIN_PAUSE_MS, DynamicPausePolicy.MAX_PAUSE_MS)
            val silenceFrames = ((utterance.sampleRate * clampedMs) / 1000L).toInt()
            val silence = ShortArray(minOf(WRITE_CHUNK_FRAMES, silenceFrames))
            var rem = silenceFrames
            while (rem > 0) {
                if (myPlaybackEpoch != playbackEpoch.get() || externalCancelled()) {
                    runCatching { track.pause(); track.flush() }
                    return true
                }
                val step = minOf(silence.size, rem)
                val written = track.write(silence, 0, step, AudioTrack.WRITE_BLOCKING)
                if (written < 0) break
                rem -= written
                synchronized(trackLock) { totalFramesSubmitted += written }
            }
        }
        return true
    }

    /** Waits until the AudioTrack hardware playback head drains queued frames so the last word is never clipped. */
    fun awaitDrain(
        myPlaybackEpoch: Int,
        maxWaitMs: Long = 1600L,
        externalCancelled: () -> Boolean = { false }
    ) {
        val (track, sampleRate, baseHead, targetFrames) = synchronized(trackLock) {
            val t = activeTrack ?: return
            val sr = activeTrackSampleRate.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
            arrayOf<Any>(t, sr, playbackBaseHeadFrames, totalFramesSubmitted)
        }.let { arr ->
            @Suppress("UNCHECKED_CAST")
            Tuple4(arr[0] as AudioTrack, arr[1] as Int, arr[2] as Long, arr[3] as Long)
        }
        if (targetFrames <= 0L) return
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            if (myPlaybackEpoch != playbackEpoch.get() || externalCancelled()) return
            val rawHead = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(baseHead + targetFrames)
            val playedSinceTurnStart = if (rawHead >= baseHead) rawHead - baseHead else rawHead
            val remainingFrames = targetFrames - playedSinceTurnStart
            if (remainingFrames <= (sampleRate / 40)) return // within ~25 ms of true DAC end
            runCatching { Thread.sleep(20L) }
        }
    }

    private data class Tuple4<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    /** Backward-compatible single-call helper delegating to synthesizePcm + writePcmBlocking. */
    fun speakBlocking(
        text: String,
        speakerId: Int,
        speed: Float,
        onPlaybackStarted: () -> Unit,
        externalCancelled: () -> Boolean = { false },
        pauseAfterMs: Long = 0L
    ): Boolean {
        val epoch = playbackEpoch.get()
        val utt = synthesizePcm(text, speakerId, speed) { epoch != playbackEpoch.get() || externalCancelled() }
            ?: return externalCancelled() || epoch != playbackEpoch.get()
        return writePcmBlocking(utt, pauseAfterMs, epoch, onPlaybackStarted, externalCancelled)
    }

    fun release() {
        stopPlayback()
        releaseTrack()
        inferenceLock.write {
            synchronized(initLock) {
                runCatching { offlineTts?.release() }
                offlineTts = null
            }
        }
    }

    private fun floatToPcm16(samples: FloatArray): ShortArray {
        val out = ShortArray(samples.size)
        for (i in samples.indices) {
            val clamped = samples[i].coerceIn(-1.0f, 1.0f)
            out[i] = (clamped * 32767.0f).toInt().toShort()
        }
        return out
    }

    private fun applyEdgeFade(pcm: ShortArray) {
        val fadeSamples = minOf(72, pcm.size / 6)
        if (fadeSamples <= 0) return
        for (i in 0 until fadeSamples) {
            val inGain = i.toFloat() / fadeSamples.toFloat()
            pcm[i] = (pcm[i] * inGain).toInt().toShort()
            val tailIdx = pcm.size - 1 - i
            pcm[tailIdx] = (pcm[tailIdx] * inGain).toInt().toShort()
        }
    }
}
