package com.blueocean.ai.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.blueocean.ai.BuildConfig
import com.blueocean.ai.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class UpdatePhase {
    IDLE,
    CHECKING,
    DOWNLOADING,
    VERIFYING,
    INSTALLING,
    RESTART_READY,
    NEEDS_INSTALL_PERMISSION,
    UP_TO_DATE,
    ERROR
}

data class AppUpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val statusText: String = "",
    val progress: Float = 0f,
    val targetVersion: String? = null,
    val pendingApkPath: String? = null
) {
    val isActiveBanner: Boolean
        get() = phase == UpdatePhase.CHECKING ||
            phase == UpdatePhase.DOWNLOADING ||
            phase == UpdatePhase.VERIFYING ||
            phase == UpdatePhase.INSTALLING ||
            phase == UpdatePhase.RESTART_READY ||
            phase == UpdatePhase.NEEDS_INSTALL_PERMISSION
}

data class GitHubReleaseInfo(
    val tagName: String,
    val releaseName: String,
    val apkAssetUrl: String,
    val apkAssetName: String,
    val apkSizeBytes: Long,
    val sha256AssetUrl: String? = null
)

/**
 * GitHub Launch Auto-Updater for BlueOcean:
 * - Checks GET /repos/{owner}/{repo}/releases/latest on app launch
 * - Host-scoped Authorization: Bearer <PAT> so 302 CDN redirects never leak auth headers
 * - Verifies packageName, versionCode, signing certificate match, and optional SHA-256
 * - Streams APK into PackageInstaller, cleans up temp APKs, and never hangs on "restarting…"
 */
class GitHubAutoUpdater(private val context: Context) {

    companion object {
        private const val TAG = "BlueOceanUpdater"
        const val PREFS_NAME = "blueocean_update_prefs"
        const val KEY_REPO = "github_repo"
        const val KEY_TOKEN = "github_token"
        const val ACTION_INSTALL_RESULT = "com.blueocean.ai.ACTION_UPDATE_INSTALL_RESULT"

        private val _state = MutableStateFlow(AppUpdateState())
        val sharedState: StateFlow<AppUpdateState> = _state.asStateFlow()

        internal fun publishState(newState: AppUpdateState) {
            _state.value = newState
        }

        fun dismissBanner() {
            _state.value = AppUpdateState(phase = UpdatePhase.IDLE)
        }

        fun cleanupStaleApks(context: Context) {
            runCatching {
                val updateDir = File(context.noBackupFilesDir, "updates")
                if (updateDir.exists()) {
                    updateDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.endsWith(".apk", ignoreCase = true)) {
                            f.delete()
                        }
                    }
                }
            }
        }

        fun restartApp(context: Context) {
            val launchIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            dismissBanner()
            runCatching { context.startActivity(launchIntent) }
            android.os.Process.killProcess(android.os.Process.myPid())
        }

        /** Pure unit-testable semver comparison: e.g., "v2.0.13" > "2.0.12". */
        fun isNewerVersion(remoteTag: String, currentVersionName: String): Boolean {
            val remoteParts = parseSemverParts(remoteTag)
            val currentParts = parseSemverParts(currentVersionName)
            val maxLen = maxOf(remoteParts.size, currentParts.size)
            for (i in 0 until maxLen) {
                val r = remoteParts.getOrElse(i) { 0 }
                val c = currentParts.getOrElse(i) { 0 }
                if (r != c) return r > c
            }
            return false
        }

        fun parseSemverParts(version: String): List<Int> {
            val clean = version.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore("-")
                .substringBefore("+")
            return clean.split(".")
                .mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
                .ifEmpty { listOf(0, 0, 0) }
        }

        /** Parses GitHub /releases/latest JSON for the arm64 APK asset (and optional .sha256). */
        fun parseLatestReleaseJson(jsonText: String): GitHubReleaseInfo? {
            return runCatching {
                val obj = JSONObject(jsonText)
                if (obj.optBoolean("draft", false)) return null
                val tag = obj.optString("tag_name", "").trim()
                if (tag.isBlank()) return null
                val name = obj.optString("name", tag).ifBlank { tag }
                val assets = obj.optJSONArray("assets") ?: return null

                var chosenApkUrl: String? = null
                var chosenApkName: String? = null
                var chosenApkSize = 0L
                var shaUrl: String? = null

                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val aName = a.optString("name", "")
                    val apiUrl = a.optString("url", "")
                    if (aName.endsWith(".sha256", ignoreCase = true) && apiUrl.isNotBlank()) {
                        shaUrl = apiUrl
                    }
                    if (aName.endsWith(".apk", ignoreCase = true) && apiUrl.isNotBlank()) {
                        val isArm64 = aName.contains("arm64", ignoreCase = true)
                        if (chosenApkUrl == null || isArm64) {
                            chosenApkUrl = apiUrl
                            chosenApkName = aName
                            chosenApkSize = a.optLong("size", 0L)
                        }
                    }
                }
                val url = chosenApkUrl ?: return null
                GitHubReleaseInfo(
                    tagName = tag,
                    releaseName = name,
                    apkAssetUrl = url,
                    apkAssetName = chosenApkName ?: "BlueOcean-update.apk",
                    apkSizeBytes = chosenApkSize,
                    sha256AssetUrl = shaUrl
                )
            }.getOrNull()
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getConfiguredRepo(): String =
        prefs.getString(KEY_REPO, null)?.trim()?.ifBlank { null }
            ?: BuildConfig.GITHUB_UPDATE_REPO.trim()

    fun getConfiguredToken(): String =
        prefs.getString(KEY_TOKEN, null)?.trim()?.ifBlank { null }
            ?: BuildConfig.GITHUB_UPDATE_TOKEN.trim()

    fun saveConfig(repo: String, token: String) {
        prefs.edit()
            .putString(KEY_REPO, repo.trim().removePrefix("https://github.com/").trim('/'))
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    fun isConfigured(): Boolean = getConfiguredRepo().contains("/")

    fun canRequestPackageInstalls(): Boolean =
        context.packageManager.canRequestPackageInstalls()

    private fun buildClient(token: String): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                val builder = req.newBuilder()
                    .header("User-Agent", "BlueOcean-Android/${BuildConfig.VERSION_NAME}")
                if (token.isNotBlank() && req.url.host.equals("api.github.com", ignoreCase = true)) {
                    builder.header("Authorization", "Bearer $token")
                    builder.header("X-GitHub-Api-Version", "2022-11-28")
                }
                chain.proceed(builder.build())
            }
            .build()
    }

    suspend fun checkAndInstallOnLaunch(manualTrigger: Boolean = false) = withContext(Dispatchers.IO) {
        val repo = getConfiguredRepo()
        val token = getConfiguredToken()
        if (!repo.contains("/")) {
            if (manualTrigger) {
                publishState(
                    AppUpdateState(
                        phase = UpdatePhase.ERROR,
                        statusText = "Set your GitHub repo (owner/repo) in Controls."
                    )
                )
            }
            return@withContext
        }

        if (manualTrigger) {
            publishState(AppUpdateState(UpdatePhase.CHECKING, "Checking GitHub for updates…"))
        }

        val client = buildClient(token)
        val fetchResult = runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/$repo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = when {
                        resp.code == 404 && token.isBlank() ->
                            "Private repo requires a GitHub token in Controls (HTTP 404)."
                        resp.code == 401 || resp.code == 403 ->
                            "GitHub token invalid, expired, or missing repo scope (HTTP ${resp.code})."
                        else -> "GitHub API HTTP ${resp.code}"
                    }
                    error(hint)
                }
                val body = resp.body?.string().orEmpty()
                parseLatestReleaseJson(body)
            }
        }
        val err = fetchResult.exceptionOrNull()
        if (err != null) {
            Log.w(TAG, "Update check failed: ${err.message}")
            if (manualTrigger) {
                publishState(AppUpdateState(UpdatePhase.ERROR, "Update check failed: ${err.message}"))
            }
            return@withContext
        }
        val release = fetchResult.getOrNull() ?: run {
            if (manualTrigger) {
                publishState(AppUpdateState(UpdatePhase.ERROR, "Latest release has no downloadable arm64 APK asset."))
            }
            return@withContext
        }

        if (!isNewerVersion(release.tagName, BuildConfig.VERSION_NAME)) {
            cleanupStaleApks(context)
            if (manualTrigger) {
                publishState(AppUpdateState(UpdatePhase.UP_TO_DATE, "Up to date (v${BuildConfig.VERSION_NAME})."))
            }
            return@withContext
        }

        publishState(
            AppUpdateState(
                phase = UpdatePhase.DOWNLOADING,
                statusText = "Updating BlueOcean to ${release.tagName}…",
                progress = 0.02f,
                targetVersion = release.tagName
            )
        )

        val updateDir = File(context.noBackupFilesDir, "updates").apply { mkdirs() }
        val apkFile = File(updateDir, "blueocean-${release.tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.apk")

        val downloadOk = runCatching {
            val req = Request.Builder()
                .url(release.apkAssetUrl)
                .header("Accept", "application/octet-stream")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("APK download failed (HTTP ${resp.code})")
                val body = resp.body ?: error("Empty APK response body")
                val total = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
                FileOutputStream(apkFile).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastEmit = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastEmit >= 512L * 1024L) {
                                lastEmit = done
                                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 0.99f) else 0.5f
                                val pct = (frac * 100f).toInt()
                                publishState(
                                    AppUpdateState(
                                        phase = UpdatePhase.DOWNLOADING,
                                        statusText = "Downloading BlueOcean ${release.tagName} ($pct%)…",
                                        progress = frac,
                                        targetVersion = release.tagName
                                    )
                                )
                            }
                        }
                    }
                    out.fd.sync()
                }
            }
            true
        }.onFailure { dlErr ->
            Log.e(TAG, "APK download failed: ${dlErr.message}", dlErr)
            apkFile.delete()
            publishState(AppUpdateState(UpdatePhase.ERROR, "Update download failed: ${dlErr.message}"))
        }.getOrDefault(false)

        if (!downloadOk) return@withContext

        publishState(
            AppUpdateState(
                phase = UpdatePhase.VERIFYING,
                statusText = "Verifying BlueOcean ${release.tagName}…",
                progress = 1f,
                targetVersion = release.tagName
            )
        )

        if (!release.sha256AssetUrl.isNullOrBlank()) {
            val expectedSha = runCatching {
                val req = Request.Builder()
                    .url(release.sha256AssetUrl)
                    .header("Accept", "application/octet-stream")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string()?.trim()?.split(Regex("\\s+"))?.firstOrNull() else null
                }
            }.getOrNull()
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = computeSha256(apkFile)
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    apkFile.delete()
                    publishState(AppUpdateState(UpdatePhase.ERROR, "Update failed SHA-256 integrity check."))
                    return@withContext
                }
            }
        }

        val verificationError = verifyApkPackageAndSignature(apkFile)
        if (verificationError != null) {
            apkFile.delete()
            publishState(AppUpdateState(UpdatePhase.ERROR, verificationError))
            return@withContext
        }

        if (!canRequestPackageInstalls()) {
            publishState(
                AppUpdateState(
                    phase = UpdatePhase.NEEDS_INSTALL_PERMISSION,
                    statusText = "BlueOcean ${release.tagName} is ready — tap to allow app updates",
                    progress = 1f,
                    targetVersion = release.tagName,
                    pendingApkPath = apkFile.absolutePath
                )
            )
            return@withContext
        }

        commitPackageInstallerSession(apkFile, release.tagName)
    }

    /** Resumes installation immediately after the user grants REQUEST_INSTALL_PACKAGES. */
    suspend fun resumePendingInstall() = withContext(Dispatchers.IO) {
        val current = sharedState.value
        val path = current.pendingApkPath ?: return@withContext
        val file = File(path)
        if (!file.exists()) {
            publishState(AppUpdateState(UpdatePhase.IDLE))
            return@withContext
        }
        if (canRequestPackageInstalls()) {
            commitPackageInstallerSession(file, current.targetVersion ?: "latest")
        }
    }

    private fun commitPackageInstallerSession(apkFile: File, versionLabel: String) {
        publishState(
            AppUpdateState(
                phase = UpdatePhase.INSTALLING,
                statusText = "Installing BlueOcean $versionLabel…",
                progress = 1f,
                targetVersion = versionLabel
            )
        )
        runCatching {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(apkFile.length())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite("blueocean_update.apk", 0, apkFile.length()).use { out ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).apply {
                    action = ACTION_INSTALL_RESULT
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                val pendingIntent = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pendingIntent.intentSender)
            }
            // 15-second watchdog so the banner can NEVER stay stuck on "Installing…" if OS defers restart
            Handler(Looper.getMainLooper()).postDelayed({
                if (sharedState.value.phase == UpdatePhase.INSTALLING) {
                    publishState(
                        AppUpdateState(
                            phase = UpdatePhase.RESTART_READY,
                            statusText = "Update ready — tap Restart Now to finish.",
                            progress = 1f,
                            targetVersion = versionLabel
                        )
                    )
                }
            }, 15_000L)
        }.onFailure { err ->
            Log.e(TAG, "PackageInstaller commit failed: ${err.message}", err)
            publishState(AppUpdateState(UpdatePhase.ERROR, "Install failed: ${err.message}"))
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkPackageAndSignature(apkFile: File): String? {
        return runCatching {
            val pm = context.packageManager
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
                ?: return "Update APK verification failed: unable to read APK metadata."
            if (archiveInfo.packageName != context.packageName) {
                return "Update APK verification failed: package name mismatch (${archiveInfo.packageName})."
            }
            if (archiveInfo.longVersionCode <= BuildConfig.VERSION_CODE.toLong()) {
                return "Update APK verification failed: remote versionCode (${archiveInfo.longVersionCode}) is not newer than installed (${BuildConfig.VERSION_CODE})."
            }

            val installedInfo = pm.getPackageInfo(context.packageName, flags)
            val archiveSigs = archiveInfo.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            val installedSigs = installedInfo.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()
            if (!archiveSigs.isNullOrEmpty() && !installedSigs.isNullOrEmpty() && archiveSigs.intersect(installedSigs).isEmpty()) {
                return "Update APK signing key mismatch: uninstall the old build once and install this release manually."
            }
            null
        }.getOrElse { err ->
            Log.e(TAG, "APK verification threw: ${err.message}", err)
            "Update APK verification failed: ${err.message ?: "unexpected error"}."
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
