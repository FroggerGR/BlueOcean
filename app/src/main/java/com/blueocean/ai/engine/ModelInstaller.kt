package com.blueocean.ai.engine

import android.content.Context
import android.os.StatFs
import android.util.Log
import com.blueocean.ai.hardware.DeviceHardwareProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

data class ModelInstallProgress(
    val modelId: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val stage: String
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (bytesDone.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * Manages local GGUF model storage in noBackupFilesDir/models (POSIX path required by native
 * llama.cpp). Verifies GGUF magic header + 85% size floor, purges removed legacy models on update,
 * guards free disk space via StatFs, and handles HTTP 416 range resets.
 */
class ModelInstaller(private val context: Context) {

    companion object {
        private const val TAG = "BlueOceanModelInstaller"
        const val DEFAULT_MODEL_EXACT_BYTES: Long = 3_450_277_824L
        const val MIN_VALID_GGUF_BYTES: Long = 200_000_000L
        private const val FREE_SPACE_SAFETY_MARGIN_BYTES: Long = 512L * 1024L * 1024L
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun modelsDir(): File {
        val dir = File(context.noBackupFilesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun modelFile(spec: ModelSpec): File = File(modelsDir(), spec.fileName)

    private fun minValidBytes(spec: ModelSpec): Long {
        val eightyFivePct = (spec.exactBytes * 85L) / 100L
        return maxOf(MIN_VALID_GGUF_BYTES, eightyFivePct)
    }

    fun hasGgufMagic(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 4L) return false
        return runCatching {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                val read = fis.read(header)
                read == 4 &&
                    header[0] == 'G'.code.toByte() &&
                    header[1] == 'G'.code.toByte() &&
                    header[2] == 'U'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    fun isInstalled(spec: ModelSpec): Boolean {
        val f = modelFile(spec)
        if (!f.exists() || !f.isFile) return false
        if (f.length() < minValidBytes(spec)) return false
        return hasGgufMagic(f)
    }

    fun deleteModel(spec: ModelSpec): Boolean {
        val main = modelFile(spec)
        val part = File(modelsDir(), "${spec.fileName}.part")
        val deletedMain = !main.exists() || main.delete()
        if (part.exists()) part.delete()
        return deletedMain
    }

    /**
     * Removes any previously downloaded GGUF models (and partial `.part` downloads) whose filenames
     * are no longer in the active ModelCatalog so updates reclaim gigabytes of storage cleanly.
     * Returns the number of legacy files removed.
     */
    fun purgeUnsupportedModels(): Int {
        val allowed = ModelCatalog.allowedFileNames()
        val allowedParts = allowed.map { "$it.part" }.toSet()
        var removed = 0
        runCatching {
            val files = modelsDir().listFiles().orEmpty()
            for (f in files) {
                if (!f.isFile) continue
                val name = f.name
                if (name.startsWith("custom_") && name.endsWith(".gguf", ignoreCase = true)) continue
                val isGgufOrPart = name.endsWith(".gguf", ignoreCase = true) ||
                    name.endsWith(".gguf.part", ignoreCase = true) ||
                    name.endsWith(".part", ignoreCase = true)
                if (isGgufOrPart && name !in allowed && name !in allowedParts) {
                    if (f.delete()) {
                        removed++
                        Log.i(TAG, "Purged legacy unsupported model file: $name")
                    }
                }
            }
        }
        return removed
    }

    fun hasEnoughFreeSpace(requiredBytes: Long): Boolean {
        return runCatching {
            val stat = StatFs(modelsDir().absolutePath)
            stat.availableBytes >= requiredBytes + FREE_SPACE_SAFETY_MARGIN_BYTES
        }.getOrDefault(true)
    }

    /** Returns the highest-capability installed model for this hardware profile. */
    fun bestInstalledModel(profile: DeviceHardwareProfile): ModelSpec? {
        val priorityOrder = listOf(
            ModelCatalog.byId(profile.recommendedPrimaryModelId),
            ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID),
            ModelCatalog.byId(ModelCatalog.SMART_MODEL_ID)
        ).distinctBy { it.id }
        return priorityOrder.firstOrNull { isInstalled(it) }
    }

    fun missingStartupModels(profile: DeviceHardwareProfile): List<ModelSpec> =
        ModelCatalog.requiredStartupModels(profile).filterNot { isInstalled(it) }

    fun findAnyInstalledGguf(): File? {
        val allowed = ModelCatalog.allowedFileNames()
        return modelsDir()
            .listFiles()
            ?.filter {
                it.isFile &&
                    it.name in allowed &&
                    it.length() >= MIN_VALID_GGUF_BYTES &&
                    hasGgufMagic(it)
            }
            ?.maxByOrNull { it.length() }
    }

    suspend fun ensureBundledModelExtracted(
        onProgress: (ModelInstallProgress) -> Unit = {}
    ): File = withContext(Dispatchers.IO) {
        val spec = ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID)
        val target = modelFile(spec)
        if (isInstalled(spec)) {
            onProgress(ModelInstallProgress(spec.id, target.length(), target.length(), "Ready"))
            return@withContext target
        }

        val assetPath = spec.assetPath
        val openedAssetPath = if (assetPath != null && runCatching {
                context.assets.open(assetPath).use { true }
            }.getOrDefault(false)
        ) {
            assetPath
        } else {
            null
        }

        if (openedAssetPath != null) {
            val tmp = File(modelsDir(), "${spec.fileName}.part")
            val expectedBytes = spec.exactBytes
            context.assets.open(openedAssetPath).use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(256 * 1024)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        copied += read
                        if (copied - lastReport >= 8L * 1024L * 1024L) {
                            lastReport = copied
                            onProgress(ModelInstallProgress(spec.id, copied, expectedBytes, "Preparing AI core…"))
                        }
                    }
                    output.fd.sync()
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress(ModelInstallProgress(spec.id, target.length(), target.length(), "Ready"))
            return@withContext target
        }

        onProgress(
            ModelInstallProgress(
                spec.id,
                0L,
                spec.exactBytes,
                "Downloading ${spec.displayName} (${spec.sizeMb} MB)…"
            )
        )
        val downloaded = downloadModelResumable(spec, onProgress)
        downloaded.getOrElse { err ->
            findAnyInstalledGguf() ?: throw err
        }
    }

    /** Resumable HTTP Range downloader for default and optional flagship models. */
    suspend fun downloadModelResumable(
        spec: ModelSpec,
        onProgress: (ModelInstallProgress) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val target = modelFile(spec)
            if (isInstalled(spec)) return@runCatching target

            val expectedBytes = spec.exactBytes
            val part = File(modelsDir(), "${spec.fileName}.part")
            val existing = if (part.exists()) part.length() else 0L
            val neededBytes = (expectedBytes - existing).coerceAtLeast(0L)
            if (!hasEnoughFreeSpace(neededBytes)) {
                error("Not enough free storage for ${spec.displayName} (${spec.sizeMb} MB needed)")
            }

            fun executeAttempt(resumeFrom: Long): Int {
                val reqBuilder = Request.Builder()
                    .url(spec.downloadUrl)
                    .header("User-Agent", "BlueOcean-Android/2.0.13")
                if (resumeFrom > 0L) {
                    reqBuilder.header("Range", "bytes=$resumeFrom-")
                }

                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416) {
                        return 416
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        error("Download failed (HTTP ${resp.code})")
                    }
                    val append = resp.code == 206 && resumeFrom > 0L
                    val body = resp.body ?: error("Empty response body")
                    val contentLen = body.contentLength()
                    val total = when {
                        contentLen > 0L && append -> resumeFrom + contentLen
                        contentLen > 0L -> contentLen
                        else -> expectedBytes
                    }
                    var written = if (append) resumeFrom else 0L

                    RandomAccessFile(part, "rw").use { raf ->
                        if (append) raf.seek(resumeFrom) else raf.setLength(0L)
                        body.byteStream().use { input ->
                            val buf = ByteArray(128 * 1024)
                            var lastReport = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                raf.write(buf, 0, n)
                                written += n
                                if (written - lastReport >= 2L * 1024L * 1024L) {
                                    lastReport = written
                                    val pct = if (total > 0L) ((written * 100L) / total).toInt().coerceIn(0, 99) else 0
                                    onProgress(
                                        ModelInstallProgress(
                                            spec.id,
                                            written,
                                            total,
                                            "Downloading ${spec.displayName} ($pct%)…"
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

            val code = executeAttempt(existing)
            if (code == 416) {
                part.delete()
                val retryCode = executeAttempt(0L)
                if (retryCode !in 200..299) {
                    error("Download failed after range reset (HTTP $retryCode)")
                }
            }

            if (part.length() < minValidBytes(spec) || !hasGgufMagic(part)) {
                part.delete()
                error("Downloaded file failed GGUF integrity verification")
            }
            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            onProgress(ModelInstallProgress(spec.id, target.length(), target.length(), "Ready"))
            target
        }
    }
}
