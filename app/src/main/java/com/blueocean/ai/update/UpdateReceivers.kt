package com.blueocean.ai.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.blueocean.ai.MainActivity

/**
 * Receives PackageInstaller commit status callbacks. Launches system confirmation UI if
 * Android requires one-time user confirmation, or transitions cleanly to RESTART_READY on success.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        Log.i("BlueOceanUpdater", "PackageInstaller status=$status msg=$message")

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                GitHubAutoUpdater.cleanupStaleApks(context)
                GitHubAutoUpdater.publishState(
                    AppUpdateState(
                        phase = UpdatePhase.RESTART_READY,
                        statusText = "Update installed — tap Restart Now to launch the new version.",
                        progress = 1f
                    )
                )
            }
            else -> {
                GitHubAutoUpdater.publishState(
                    AppUpdateState(
                        phase = UpdatePhase.ERROR,
                        statusText = if (message.isNotBlank()) "Update error: $message" else "Update installation did not complete."
                    )
                )
            }
        }
    }
}

/**
 * Runs after Android replaces our APK via PackageInstaller.
 * Always cleans up temp APKs and posts a high-priority tap-to-reopen notification because
 * Android 14–16 / Samsung One UI silently suppresses background startActivity() from receivers.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    companion object {
        private const val CHANNEL_ID = "blueocean_updates"
        private const val NOTIF_ID = 4207
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Log.i("BlueOceanUpdater", "MY_PACKAGE_REPLACED received — cleaning up & notifying relaunch")

        GitHubAutoUpdater.cleanupStaleApks(context)
        GitHubAutoUpdater.dismissBanner()

        val launchIntent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent(context, MainActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

        // Always post the tap-to-reopen notification first (Android 14–16 BAL silently blocks startActivity without throwing)
        postRestartNotification(context, launchIntent)
        runCatching { context.startActivity(launchIntent) }
    }

    private fun postRestartNotification(context: Context, launchIntent: Intent) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "BlueOcean Updates",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("BlueOcean updated")
                .setContentText("Tap to reopen BlueOcean.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID, notif)
        }
    }
}
