package com.uacompanion.riko

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CapturedNotification(
    val appName: String,
    val packageName: String,
    val title: String,
    val body: String,
    val timestampMs: Long
)

/**
 * Passive inbox/alert observer giving Yue visibility into recent emails, WhatsApp,
 * Telegram, and SMS notifications once the user grants Notification Access.
 */
class YueNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnectedFlag = true
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        isConnectedFlag = false
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val item = sbn ?: return
        if (item.isOngoing) return
        val pkg = item.packageName ?: return
        if (pkg == applicationContext.packageName) return

        val extras = item.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val body = bigText.ifBlank { text }
        if (title.isBlank() && body.isBlank()) return

        val appLabel = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }

        val entry = CapturedNotification(
            appName = appLabel,
            packageName = pkg,
            title = title.take(120),
            body = body.take(450),
            timestampMs = item.postTime
        )

        synchronized(lock) {
            val dupIdx = recentList.indexOfFirst {
                it.packageName == entry.packageName &&
                    it.title == entry.title &&
                    it.body == entry.body
            }
            if (dupIdx >= 0) recentList.removeAt(dupIdx)
            recentList.add(0, entry)
            if (recentList.size > 40) {
                recentList.subList(40, recentList.size).clear()
            }
        }
    }

    companion object {
        private val lock = Any()
        private val recentList = mutableListOf<CapturedNotification>()

        @Volatile
        var isConnectedFlag: Boolean = false
            private set

        fun isEnabled(context: Context): Boolean {
            if (isConnectedFlag) return true
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val expected = ComponentName(context, YueNotificationListener::class.java).flattenToString()
            return flat.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        fun getRecent(appFilter: String = "", limit: Int = 12): List<CapturedNotification> {
            val q = appFilter.trim().lowercase(Locale.US)
            synchronized(lock) {
                val filtered = if (q.isBlank()) {
                    recentList
                } else {
                    recentList.filter {
                        it.appName.lowercase(Locale.US).contains(q) ||
                            it.packageName.lowercase(Locale.US).contains(q) ||
                            it.title.lowercase(Locale.US).contains(q)
                    }
                }
                return filtered.take(limit)
            }
        }

        fun formatRecentSummary(items: List<CapturedNotification>): String {
            if (items.isEmpty()) return "No matching recent notifications captured yet."
            val fmt = SimpleDateFormat("HH:mm", Locale.US)
            return items.joinToString("\n") { n ->
                val time = fmt.format(Date(n.timestampMs))
                "[$time] ${n.appName}: ${n.title} — ${n.body}".take(280)
            }
        }
    }
}
