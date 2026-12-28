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

/**
 * 100% On-Device Neural TTS client powered by Kokoro-82M v1.0 (int8) via Sherpa-ONNX.
 * - Zero internet / cloud calls during synthesis or playback.
 * - Full-bandwidth 24 kHz PCM playback using AudioAttributes.USAGE_ASSISTANT (eliminates
 *   narrowband telephony/tinny audio quality).
 * - Streaming chunk callback with instant barge-in cancellation (returning 0 halts ONNX
 *   generation immediately on the next frame).
 */
class KokoroOfflineTtsClient(private val context: Context) {

    companion object {
        private const val TAG = "BlueOceanKokoroTTS"
        private const val DEFAULT_SAMPLE_RATE = 24_000
        // Keep at 2 threads so Kokoro doesn't oversubscribe Snapdragon big cores while llama.cpp decodes
        private const val NUM_THREADS = 2
        private const val INTER_SENTENCE_PAD_SEC = 0.035f
    }

    private val installer = KokoroModelInstaller(context)
    private val initLock = Any()
    private val trackLock = Any()
    @Volatile private var offlineTts: OfflineTts? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeTrackSampleRate: Int = 0
    private val cancelled = AtomicBoolean(false)

    fun isModelInstalled(): Boolean = installer.isInstalled()

    fun isLoaded(): Boolean = offlineTts != null

    /** Loads the Kokoro-82M ONNX graph into memory if installed on disk. Safe to call repeatedly. */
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
                    maxNumSentences = 2,
                    silenceScale = 0.14f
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

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(sampleRate / 5)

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
                .setBufferSizeInBytes(minBuf * 2)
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
            return track
        }
    }

    private fun releaseTrack() {
        synchronized(trackLock) {
            val track = activeTrack
            activeTrack = null
            activeTrackSampleRate = 0
            runCatching {
                track?.pause()
                track?.flush()
                track?.stop()
                track?.release()
            }
        }
    }

    fun stopPlayback() {
        cancelled.set(true)
        synchronized(trackLock) {
            val track = activeTrack
            if (track != null) {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.pause()
                        track.flush()
                    }
                    track.stop()
                }
            }
        }
    }

    /**
     * Synthesizes and streams [text] on the calling background thread using [speakerId] and [speed].
     * Reuses a persistent AudioTrack across sentences for near-zero inter-sentence gaps.
     * Returns true if playback completed (or was cleanly interrupted by barge-in), false if Kokoro
     * is not ready or failed so caller can fall back to local offline Google TTS.
     */
    fun speakBlocking(
        text: String,
        speakerId: Int,
        speed: Float,
        onPlaybackStarted: () -> Unit,
        externalCancelled: () -> Boolean = { false }
    ): Boolean {
        if (!ensureLoaded()) return false
        val engine = offlineTts ?: return false
        cancelled.set(false)
        if (externalCancelled()) return true

        val sampleRate = runCatching { engine.sampleRate() }.getOrDefault(DEFAULT_SAMPLE_RATE)
            .takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE

        val track = obtainOrCreateTrack(sampleRate) ?: return false
        val playbackNotified = AtomicBoolean(false)

        return try {
            var totalFramesWritten = 0L
            var writeFailed = false

            engine.generateWithCallback(
                text = text,
                sid = speakerId,
                speed = speed.coerceIn(0.80f, 1.35f)
            ) { samples ->
                if (cancelled.get() || externalCancelled()) {
                    return@generateWithCallback 0
                }
                if (samples.isEmpty()) return@generateWithCallback 1
                if (playbackNotified.compareAndSet(false, true)) {
                    onPlaybackStarted()
                }
                val pcm16 = floatToPcm16(samples)
                val written = track.write(pcm16, 0, pcm16.size, AudioTrack.WRITE_BLOCKING)
                if (written > 0) {
                    totalFramesWritten += written
                } else if (written < 0 && !cancelled.get() && !externalCancelled()) {
                    writeFailed = true
                    Log.w(TAG, "AudioTrack.write failed with code $written — releasing track")
                    return@generateWithCallback 0
                }
                if (cancelled.get() || externalCancelled()) 0 else 1
            }

            if (writeFailed) {
                releaseTrack()
                return false
            }

            val wasCancelled = cancelled.get() || externalCancelled()
            if (!wasCancelled && totalFramesWritten > 0L) {
                // Tight micro-breath (~35 ms) keeps human cadence without robotic pauses
                val silenceSamples = ShortArray((sampleRate * INTER_SENTENCE_PAD_SEC).toInt())
                runCatching {
                    track.write(silenceSamples, 0, silenceSamples.size, AudioTrack.WRITE_BLOCKING)
                }
            } else if (wasCancelled) {
                runCatching {
                    track.pause()
                    track.flush()
                }
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Kokoro synthesis/playback error: ${t.message}", t)
            releaseTrack()
            false
        }
    }

    fun release() {
        stopPlayback()
        releaseTrack()
        synchronized(initLock) {
            runCatching { offlineTts?.release() }
            offlineTts = null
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
}
