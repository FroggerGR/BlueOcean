package com.blueocean.ai.assistant

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.ArrayDeque

data class LocalNotificationItem(
    val packageName: String,
    val appLabel: String,
    val postTimeMs: Long,
    val title: String,
    val text: String,
    val category: String
)

/**
 * Opt-in, 100% on-device notification ring buffer (zero cloud upload, zero unencrypted disk dump).
 * Enables Siri-style local awareness ("Did my doctor's office text me?", "Summarize missed messages")
 * while excluding sensitive password-manager and auth packages.
 */
class BlueOceanNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationContextBridge.setConnected(true)
        runCatching {
            activeNotifications?.forEach { recordNotification(it) }
        }
    }

    override fun onListenerDisconnected() {
        NotificationContextBridge.setConnected(false)
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) recordNotification(sbn)
    }

    private fun recordNotification(sbn: StatusBarNotification) {
        val pkg = sbn.packageName.orEmpty()
        if (pkg.isBlank() || pkg == packageName) return
        if (NotificationContextBridge.isDeniedPackage(pkg)) return

        val notif = sbn.notification ?: return
        val category = notif.category.orEmpty()
        if ((notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 && category != Notification.CATEGORY_CALL) {
            return
        }
        if (category == Notification.CATEGORY_ALARM) return

        val extras = notif.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        val appLabel = runCatching {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))

        NotificationContextBridge.push(
            LocalNotificationItem(
                packageName = pkg,
                appLabel = appLabel,
                postTimeMs = sbn.postTime,
                title = title.take(120),
                text = text.take(240),
                category = category
            )
        )
    }
}

object NotificationContextBridge {
    private const val MAX_ITEMS = 40
    private const val TTL_MS = 6L * 60L * 60L * 1000L // 6 hours

    private val deniedSubstrings = listOf(
        "1password", "onepassword", "bitwarden", "keepass", "lastpass", "dashlane", "proton.pass", "nordpass", "enpass", "roboform",
        "authenticator", "authy", "duo.mobile", "okta"
    )

    private val lock = Any()
    private val buffer = ArrayDeque<LocalNotificationItem>(MAX_ITEMS)

    @Volatile
    var isConnected: Boolean = false
        private set

    fun setConnected(connected: Boolean) {
        isConnected = connected
    }

    fun isDeniedPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return deniedSubstrings.any { lower.contains(it) }
    }

    fun push(item: LocalNotificationItem) {
        synchronized(lock) {
            pruneLocked(System.currentTimeMillis())
            buffer.removeAll { it.packageName == item.packageName && it.title == item.title && it.text == item.text }
            if (buffer.size >= MAX_ITEMS) buffer.removeFirst()
            buffer.addLast(item)
        }
    }

    fun queryRecent(filterQuery: String = "", maxItems: Int = 10): List<LocalNotificationItem> {
        val now = System.currentTimeMillis()
        val q = filterQuery.trim().lowercase()
        return synchronized(lock) {
            pruneLocked(now)
            buffer.toList().asReversed()
                .filter { item ->
                    q.isBlank() ||
                        item.appLabel.lowercase().contains(q) ||
                        item.title.lowercase().contains(q) ||
                        item.text.lowercase().contains(q)
                }
                .take(maxItems.coerceIn(1, 25))
        }
    }

    fun clear() {
        synchronized(lock) { buffer.clear() }
    }

    private fun pruneLocked(nowMs: Long) {
        while (buffer.isNotEmpty() && nowMs - buffer.first().postTimeMs > TTL_MS) {
            buffer.removeFirst()
        }
    }
}
