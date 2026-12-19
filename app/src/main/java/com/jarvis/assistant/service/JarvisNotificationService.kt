package com.jarvis.assistant.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.ArrayDeque

/**
 * Keeps an in-memory rolling buffer of the latest 25 notifications (WhatsApp, Messenger, SMS, etc.)
 * so Jarvis can read them aloud when the user invokes read_notifications.
 */
class JarvisNotificationService : NotificationListenerService() {

    data class NotifEntry(
        val packageName: String,
        val title: String,
        val text: String,
        val timestampMs: Long
    )

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return // Ignore Jarvis's own persistent notification.

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?.ifBlank { null }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (title.isEmpty() && body.isEmpty()) return

        synchronized(recentNotifications) {
            if (recentNotifications.size >= MAX_ENTRIES) {
                recentNotifications.removeFirst()
            }
            recentNotifications.addLast(
                NotifEntry(
                    packageName = pkg,
                    title = title.take(80),
                    text = body.take(240),
                    timestampMs = sbn.postTime
                )
            )
        }
    }

    companion object {
        private const val MAX_ENTRIES = 25
        private val recentNotifications = ArrayDeque<NotifEntry>(MAX_ENTRIES)

        fun getLatest(limit: Int = 10, packageFilter: String? = null): List<NotifEntry> {
            val filter = packageFilter?.trim()?.lowercase().orEmpty()
            synchronized(recentNotifications) {
                val list = recentNotifications.toList().asReversed()
                val filtered = if (filter.isEmpty()) {
                    list
                } else {
                    list.filter {
                        it.packageName.lowercase().contains(filter) ||
                            it.title.lowercase().contains(filter)
                    }
                }
                return filtered.take(limit.coerceIn(1, MAX_ENTRIES))
            }
        }

        fun isEnabled(context: Context): Boolean {
            val flat = ComponentName(context, JarvisNotificationService::class.java).flattenToString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            return enabled.split(':').any { it.equals(flat, ignoreCase = true) }
        }
    }
}
