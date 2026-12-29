package com.blueocean.ai.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext

data class TokenStreamEvent(
    val piece: String,
    val tokenIndex: Int,
    val tokensPerSec: Double,
    val kvPrefixHits: Int = 0,
    val isDone: Boolean = false
)

interface TokenCallback {
    fun onTokenBytes(utf8: ByteArray)
}

class NativeLlamaBridge {

    @Volatile
    private var loadedPath: String? = null

    companion object {
        @Volatile
        private var nativeLoaded = false

        fun ensureLoaded(): Boolean {
            if (!nativeLoaded) {
                synchronized(this) {
                    if (!nativeLoaded) {
                        nativeLoaded = runCatching {
                            System.loadLibrary("blueocean_llama")
                            true
                        }.getOrDefault(false)
                    }
                }
            }
            return nativeLoaded
        }
    }

    external fun nativeInitBackend()
    external fun nativeGetSystemInfo(): String
    external fun nativeGetLastKvPrefixHits(): Int
    external fun nativeLoadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        useMmap: Boolean
    ): Boolean
    external fun nativeUnloadModel()
    external fun nativeCancelGeneration()
    external fun nativeGenerateStream(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        callback: TokenCallback
    ): Int

    fun isModelLoaded(path: String? = null): Boolean {
        val current = loadedPath ?: return false
        return path == null || current == path
    }

    fun systemInfo(): String {
        return if (ensureLoaded()) {
            runCatching { nativeGetSystemInfo() }.getOrDefault("ARM64 Native Runtime")
        } else {
            "JVM Test / Fallback Mode"
        }
    }

    fun lastKvPrefixHits(): Int {
        return if (ensureLoaded()) {
            runCatching { nativeGetLastKvPrefixHits() }.getOrDefault(0)
        } else {
            0
        }
    }

    suspend fun loadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        useMmap: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        if (!ensureLoaded()) return@withContext false
        nativeInitBackend()
        val ok = nativeLoadModel(modelPath, nCtx, nThreads, nBatch, useMmap)
        loadedPath = if (ok) modelPath else null
        ok
    }

    suspend fun unloadModel() = withContext(Dispatchers.IO) {
        if (ensureLoaded()) {
            nativeUnloadModel()
        }
        loadedPath = null
    }

    fun cancel() {
        if (ensureLoaded()) {
            nativeCancelGeneration()
        }
    }

    fun generateStream(
        prompt: String,
        maxTokens: Int,
        temperature: Float = 0.55f,
        topP: Float = 0.9f,
        topK: Int = 40
    ): Flow<TokenStreamEvent> = callbackFlow {
        if (!ensureLoaded() || loadedPath == null) {
            close(IllegalStateException("Native model not loaded"))
            return@callbackFlow
        }
        val startNs = System.nanoTime()
        var count = 0
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        val pendingBytes = java.io.ByteArrayOutputStream(16)
        val cb = object : TokenCallback {
            override fun onTokenBytes(utf8: ByteArray) {
                pendingBytes.write(utf8)
                val all = pendingBytes.toByteArray()
                val inBuf = java.nio.ByteBuffer.wrap(all)
                val outBuf = java.nio.CharBuffer.allocate(all.size * 2 + 1)
                utf8Decoder.decode(inBuf, outBuf, false)
                outBuf.flip()
                pendingBytes.reset()
                if (inBuf.hasRemaining()) {
                    val rem = ByteArray(inBuf.remaining())
                    inBuf.get(rem)
                    pendingBytes.write(rem)
                }
                val piece = outBuf.toString()
                if (piece.isEmpty()) return
                count++
                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                trySend(
                    TokenStreamEvent(
                        piece = piece,
                        tokenIndex = count,
                        tokensPerSec = count / elapsedSec,
                        kvPrefixHits = 0,
                        isDone = false
                    )
                )
            }
        }
        withContext(Dispatchers.IO) {
            nativeGenerateStream(prompt, maxTokens, temperature, topP, topK, cb)
            val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
            val kvHits = lastKvPrefixHits()
            trySend(
                TokenStreamEvent(
                    piece = "",
                    tokenIndex = count,
                    tokensPerSec = count / elapsedSec,
                    kvPrefixHits = kvHits,
                    isDone = true
                )
            )
            close()
        }
        awaitClose { cancel() }
    }.buffer(Channel.UNLIMITED)
}
