package com.blueocean.ai.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

data class KokoroInstallProgress(
    val bytesDone: Long,
    val totalBytes: Long,
    val stage: String
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesDone.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Downloads and verifies the uncompressed on-device Kokoro-82M v1.0 (int8) neural TTS assets
 * directly from Hugging Face into noBackupFilesDir/tts/kokoro-v1_0/ so voice calls run
 * 100% offline on Snapdragon 8 Gen 3 with studio-grade female voices.
 */
class KokoroModelInstaller(private val context: Context) {

    data class AssetFile(
        val fileName: String,
        val url: String,
        val expectedBytes: Long
    )

    companion object {
        const val DIR_NAME = "kokoro-v1_0"
        private const val BASE_URL =
            "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main"

        val requiredAssets: List<AssetFile> = listOf(
            AssetFile("tokens.txt", "$BASE_URL/tokens.txt", 687L),
            AssetFile("lexicon-us-en.txt", "$BASE_URL/lexicon-us-en.txt", 5_956_885L),
            AssetFile("voices.bin", "$BASE_URL/voices.bin", 28_200_960L),
            AssetFile("model.int8.onnx", "$BASE_URL/model.int8.onnx", 114_260_535L)
        )

        val TOTAL_EXPECTED_BYTES: Long = requiredAssets.sumOf { it.expectedBytes }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun modelDir(): File {
        val dir = File(File(context.noBackupFilesDir, "tts"), DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun assetFile(fileName: String): File = File(modelDir(), fileName)

    fun isInstalled(): Boolean = requiredAssets.all { asset ->
        val f = assetFile(asset.fileName)
        val minBytes = (asset.expectedBytes * 85L) / 100L
        f.exists() && f.isFile && f.length() >= minBytes.coerceAtLeast(100L)
    }

    suspend fun ensureInstalled(
        onProgress: (KokoroInstallProgress) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = modelDir()
            if (isInstalled()) {
                onProgress(KokoroInstallProgress(TOTAL_EXPECTED_BYTES, TOTAL_EXPECTED_BYTES, "Neural voice ready"))
                return@runCatching dir
            }

            var completedBytesBeforeCurrent = 0L
            for (asset in requiredAssets) {
                val target = assetFile(asset.fileName)
                val minBytes = (asset.expectedBytes * 85L) / 100L
                if (target.exists() && target.isFile && target.length() >= minBytes.coerceAtLeast(100L)) {
                    completedBytesBeforeCurrent += target.length()
                    continue
                }

                val part = File(dir, "${asset.fileName}.part")
                val existing = if (part.exists()) part.length() else 0L

                fun attemptDownload(resumeFrom: Long): Int {
                    val req = Request.Builder()
                        .url(asset.url)
                        .header("User-Agent", "BlueOcean-Android/2.0")
                        .apply {
                            if (resumeFrom > 0L) header("Range", "bytes=$resumeFrom-")
                        }
                        .build()

                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.code == 416) return 416
                        if (!resp.isSuccessful && resp.code != 206) {
                            error("Kokoro asset ${asset.fileName} download failed (HTTP ${resp.code})")
                        }
                        val append = resp.code == 206 && resumeFrom > 0L
                        val body = resp.body ?: error("Empty body for ${asset.fileName}")
                        var written = if (append) resumeFrom else 0L

                        RandomAccessFile(part, "rw").use { raf ->
                            if (append) raf.seek(resumeFrom) else raf.setLength(0L)
                            body.byteStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                var lastReport = 0L
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    raf.write(buf, 0, n)
                                    written += n
                                    if (written - lastReport >= 512L * 1024L) {
                                        lastReport = written
                                        val totalDone = (completedBytesBeforeCurrent + written)
                                            .coerceAtMost(TOTAL_EXPECTED_BYTES)
                                        val pct = ((totalDone * 100L) / TOTAL_EXPECTED_BYTES).toInt().coerceIn(0, 99)
                                        onProgress(
                                            KokoroInstallProgress(
                                                bytesDone = totalDone,
                                                totalBytes = TOTAL_EXPECTED_BYTES,
                                                stage = "Downloading offline neural voice ($pct%)…"
                                            )
                                        )
                                    }
                                }
                            }
                            raf.fd.sync()
                        }
                        return resp.code
                    }
                }

                val code = attemptDownload(existing)
                if (code == 416) {
                    part.delete()
                    val retryCode = attemptDownload(0L)
                    if (retryCode !in 200..299) {
                        error("Kokoro asset ${asset.fileName} failed after range reset (HTTP $retryCode)")
                    }
                }

                if (part.length() < minBytes.coerceAtLeast(100L)) {
                    part.delete()
                    error("Kokoro asset ${asset.fileName} failed size check (${part.length()} bytes)")
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                completedBytesBeforeCurrent += target.length()
            }

            onProgress(KokoroInstallProgress(TOTAL_EXPECTED_BYTES, TOTAL_EXPECTED_BYTES, "Offline neural voice ready"))
            dir
        }
    }
}
