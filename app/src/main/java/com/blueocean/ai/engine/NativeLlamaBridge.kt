package com.blueocean.ai.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
    val isDone: Boolean = false,
    val errorCode: Int = 0
)

class NativeInferenceException(val errorCode: Int, message: String) : RuntimeException(message)

interface TokenCallback {
    fun onTokenBytes(utf8: ByteArray)
}

class NativeLlamaBridge {

    @Volatile
    private var loadedPath: String? = null

    @Volatile
    private var cachedCapabilities: Int? = null

    companion object {
        const val CAP_FLASH_ATTN = 1 shl 1
        const val CAP_KV_Q8_0 = 1 shl 2
        const val CAP_GBNF_GRAMMAR = 1 shl 3
        const val CAP_LORA_ADAPTERS = 1 shl 4
        const val CAP_EMBEDDINGS = 1 shl 5
        const val CAP_REPEAT_PENALTY = 1 shl 6
        const val CAP_BIG_CORE_AFFINITY = 1 shl 7
        const val CAP_OPENCL_GPU = 1 shl 10
        const val CAP_HEXAGON_NPU = 1 shl 11

        @Volatile
        private var nativeLoaded = false

        fun configureDspLibraryPath(nativeLibDir: String?) {
            if (nativeLibDir.isNullOrBlank()) return
            runCatching {
                val vendorDspPaths = "/odm/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp"
                android.system.Os.setenv("ADSP_LIBRARY_PATH", "$nativeLibDir;$vendorDspPaths", true)
            }
        }

        fun ensureLoaded(nativeLibDir: String? = null): Boolean {
            if (!nativeLibDir.isNullOrBlank()) {
                configureDspLibraryPath(nativeLibDir)
            }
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

    external fun nativeSetCacheDir(cacheDir: String)
    external fun nativeInitBackend()
    external fun nativeGetCapabilities(): Int
    external fun nativeGetSystemInfo(): String
    external fun nativeGetLastKvPrefixHits(): Int
    external fun nativeGetActiveGpuLayers(): Int
    external fun nativeGetContextSize(): Int
    external fun nativeUpdateThreads(nThreads: Int, nThreadsBatch: Int)
    external fun nativeLoadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        useMmap: Boolean
    ): Boolean
    external fun nativeLoadModelEx(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        useMmap: Boolean,
        nGpuLayers: Int,
        flashAttn: Boolean,
        kvCacheType: Int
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
    external fun nativeGenerateStreamEx(
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        repeatLastN: Int,
        grammarStr: String?,
        grammarRoot: String?,
        callback: TokenCallback
    ): Int
    external fun nativeLoadLoraAdapter(adapterPath: String): Long
    external fun nativeSetLoraAdapter(adapterHandle: Long, scale: Float): Boolean
    external fun nativeClearLoraAdapters()
    external fun nativeFreeLoraAdapter(adapterHandle: Long)
    external fun nativeWarmupPrefix(prompt: String): Int
    external fun nativeSaveKvState(filePath: String): Boolean
    external fun nativeLoadKvState(filePath: String): Int

    fun setCacheDir(cacheDir: String) {
        if (cacheDir.isNotBlank() && ensureLoaded()) {
            runCatching { nativeSetCacheDir(cacheDir) }
        }
    }

    fun capabilities(): Int {
        cachedCapabilities?.let { return it }
        val caps = if (ensureLoaded()) {
            runCatching { nativeGetCapabilities() }.getOrDefault(0)
        } else {
            0
        }
        cachedCapabilities = caps
        return caps
    }

    fun hasCapability(flag: Int): Boolean = (capabilities() and flag) != 0

    fun isModelLoaded(path: String? = null): Boolean {
        val current = loadedPath ?: return false
        return path == null || current == path
    }

    fun activeGpuLayers(): Int = if (ensureLoaded()) {
        runCatching { nativeGetActiveGpuLayers() }.getOrDefault(0)
    } else 0

    fun activeContextSize(): Int = if (ensureLoaded()) {
        runCatching { nativeGetContextSize() }.getOrDefault(0)
    } else 0

    fun activeBackendLabel(): String {
        val gpuLayers = activeGpuLayers()
        val loaded = isModelLoaded()
        return when {
            hasCapability(CAP_HEXAGON_NPU) && (!loaded || gpuLayers > 0) ->
                if (loaded) "Hexagon NPU (${gpuLayers}L) + CPU" else "Hexagon NPU"
            hasCapability(CAP_OPENCL_GPU) && (!loaded || gpuLayers > 0) ->
                if (loaded) "Adreno OpenCL GPU (${gpuLayers}L) + CPU" else "Adreno OpenCL GPU"
            else -> "ARM64 CPU"
        }
    }

    suspend fun warmupPrefix(prompt: String): Int = withContext(Dispatchers.IO) {
        if (prompt.isBlank() || !ensureLoaded() || loadedPath == null) return@withContext 0
        runCatching { nativeWarmupPrefix(prompt) }.getOrDefault(0)
    }

    suspend fun saveKvState(filePath: String): Boolean = withContext(Dispatchers.IO) {
        if (filePath.isBlank() || !ensureLoaded() || loadedPath == null) return@withContext false
        runCatching { nativeSaveKvState(filePath) }.getOrDefault(false)
    }

    suspend fun loadKvState(filePath: String): Int = withContext(Dispatchers.IO) {
        if (filePath.isBlank() || !ensureLoaded() || loadedPath == null) return@withContext 0
        runCatching { nativeLoadKvState(filePath) }.getOrDefault(0)
    }

    /** Sequentially touches GGUF pages on IO dispatcher so UFS 4.0 pages are hot in OS page cache. */
    suspend fun prewarmModelFilePages(modelFile: java.io.File) = withContext(Dispatchers.IO) {
        if (!modelFile.exists() || !modelFile.isFile) return@withContext
        runCatching {
            val buf = ByteArray(2 * 1024 * 1024)
            modelFile.inputStream().use { ins ->
                while (ins.read(buf) > 0) {
                    // Populate kernel page cache sequentially
                }
            }
        }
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

    fun updateThreads(nThreads: Int, nThreadsBatch: Int) {
        if (ensureLoaded()) {
            runCatching {
                nativeUpdateThreads(nThreads.coerceAtLeast(2), nThreadsBatch.coerceAtLeast(nThreads))
            }
        }
    }

    suspend fun loadModel(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        useMmap: Boolean,
        nGpuLayers: Int = 99,
        flashAttn: Boolean = true,
        kvCacheType: Int = 1 // 1 = Q8_0
    ): Boolean = withContext(Dispatchers.IO) {
        if (!ensureLoaded()) return@withContext false
        nativeInitBackend()
        val ok = if (hasCapability(CAP_KV_Q8_0) || hasCapability(CAP_FLASH_ATTN)) {
            runCatching {
                nativeLoadModelEx(
                    modelPath = modelPath,
                    nCtx = nCtx,
                    nThreads = nThreads,
                    nBatch = nBatch,
                    useMmap = useMmap,
                    nGpuLayers = if (hasCapability(CAP_OPENCL_GPU) || hasCapability(CAP_HEXAGON_NPU)) nGpuLayers else 0,
                    flashAttn = flashAttn,
                    kvCacheType = kvCacheType
                )
            }.getOrElse {
                nativeLoadModel(modelPath, nCtx, nThreads, nBatch, useMmap)
            }
        } else {
            nativeLoadModel(modelPath, nCtx, nThreads, nBatch, useMmap)
        }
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
            runCatching { nativeCancelGeneration() }
        }
    }

    suspend fun loadLoraAdapter(adapterPath: String): Long = withContext(Dispatchers.IO) {
        if (!ensureLoaded() || !hasCapability(CAP_LORA_ADAPTERS)) return@withContext 0L
        runCatching { nativeLoadLoraAdapter(adapterPath) }.getOrDefault(0L)
    }

    suspend fun setLoraAdapter(adapterHandle: Long, scale: Float = 1.0f): Boolean = withContext(Dispatchers.IO) {
        if (!ensureLoaded() || !hasCapability(CAP_LORA_ADAPTERS)) return@withContext false
        runCatching { nativeSetLoraAdapter(adapterHandle, scale) }.getOrDefault(false)
    }

    suspend fun clearLoraAdapters() = withContext(Dispatchers.IO) {
        if (!ensureLoaded() || !hasCapability(CAP_LORA_ADAPTERS)) return@withContext
        runCatching { nativeClearLoraAdapters() }
    }

    suspend fun freeLoraAdapter(adapterHandle: Long) = withContext(Dispatchers.IO) {
        if (adapterHandle == 0L || !ensureLoaded() || !hasCapability(CAP_LORA_ADAPTERS)) return@withContext
        runCatching { nativeFreeLoraAdapter(adapterHandle) }
    }

    fun generateStream(
        prompt: String,
        maxTokens: Int,
        temperature: Float = 0.55f,
        topP: Float = 0.9f,
        topK: Int = 40,
        repeatPenalty: Float = 1.08f,
        repeatLastN: Int = 64,
        grammar: String? = null,
        grammarRoot: String = "root"
    ): Flow<TokenStreamEvent> = callbackFlow {
        if (!ensureLoaded() || loadedPath == null) {
            close(IllegalStateException("Native model not loaded"))
            return@callbackFlow
        }
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) cancel()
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
        var completedNormally = false
        try {
            withContext(Dispatchers.IO) {
                val useExtended = hasCapability(CAP_REPEAT_PENALTY) ||
                    (!grammar.isNullOrBlank() && hasCapability(CAP_GBNF_GRAMMAR))
                val rc = if (useExtended) {
                    runCatching {
                        nativeGenerateStreamEx(
                            prompt = prompt,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            topP = topP,
                            topK = topK,
                            repeatPenalty = repeatPenalty,
                            repeatLastN = repeatLastN,
                            grammarStr = if (hasCapability(CAP_GBNF_GRAMMAR)) grammar else null,
                            grammarRoot = grammarRoot,
                            callback = cb
                        )
                    }.getOrElse {
                        nativeGenerateStream(prompt, maxTokens, temperature, topP, topK, cb)
                    }
                } else {
                    nativeGenerateStream(prompt, maxTokens, temperature, topP, topK, cb)
                }

                // Flush any remaining trailing UTF-8 bytes
                val tail = pendingBytes.toByteArray()
                if (tail.isNotEmpty()) {
                    val inBuf = java.nio.ByteBuffer.wrap(tail)
                    val outBuf = java.nio.CharBuffer.allocate(tail.size * 2 + 2)
                    utf8Decoder.decode(inBuf, outBuf, true)
                    utf8Decoder.flush(outBuf)
                    outBuf.flip()
                    val tailPiece = outBuf.toString()
                    if (tailPiece.isNotEmpty()) {
                        count++
                        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                        trySend(
                            TokenStreamEvent(
                                piece = tailPiece,
                                tokenIndex = count,
                                tokensPerSec = count / elapsedSec,
                                kvPrefixHits = 0,
                                isDone = false
                            )
                        )
                    }
                }

                val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                val kvHits = lastKvPrefixHits()
                completedNormally = true
                if (rc < 0) {
                    trySend(
                        TokenStreamEvent(
                            piece = "",
                            tokenIndex = count,
                            tokensPerSec = count / elapsedSec,
                            kvPrefixHits = kvHits,
                            isDone = true,
                            errorCode = rc
                        )
                    )
                    close(NativeInferenceException(rc, "Native llama.cpp inference error (code=$rc)"))
                } else {
                    trySend(
                        TokenStreamEvent(
                            piece = "",
                            tokenIndex = count,
                            tokensPerSec = count / elapsedSec,
                            kvPrefixHits = kvHits,
                            isDone = true,
                            errorCode = 0
                        )
                    )
                    close()
                }
            }
        } finally {
            cancelHandle?.dispose()
        }
        awaitClose {
            if (!completedNormally) cancel()
        }
    }.buffer(Channel.UNLIMITED)
}
