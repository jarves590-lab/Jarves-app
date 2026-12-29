package com.jarvis.assistant.service

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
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
        val timestampMs: Long,
        val replyAction: Notification.Action? = null,
        val remoteInput: RemoteInput? = null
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

        // Capture RemoteInput reply action (WhatsApp, Messenger, Instagram, Telegram, SMS, etc.)
        // checking both standard actions and WearableExtender actions.
        var foundAction: Notification.Action? = null
        var foundInput: RemoteInput? = null
        val candidateActions = ArrayList<Notification.Action>()
        sbn.notification?.actions?.let { candidateActions.addAll(it) }
        sbn.notification?.let { notif ->
            runCatching {
                Notification.WearableExtender(notif).actions?.let { candidateActions.addAll(it) }
            }
        }
        for (action in candidateActions) {
            val inputs = action.remoteInputs ?: continue
            val ri = inputs.firstOrNull { it.allowFreeFormInput }
            if (ri != null && action.actionIntent != null) {
                foundAction = action
                foundInput = ri
                break
            }
        }

        val entry = NotifEntry(
            packageName = pkg,
            title = title.take(80),
            text = body.take(240),
            timestampMs = sbn.postTime,
            replyAction = foundAction,
            remoteInput = foundInput
        )

        // Cache active incoming call notification actions (Phone, WhatsApp, WhatsApp Business, Messenger, Instagram)
        val isCallNotif = sbn.notification?.category == Notification.CATEGORY_CALL ||
            pkg in CALL_PACKAGES && (
                title.lowercase().contains("call") ||
                    body.lowercase().contains("calling") ||
                    body.lowercase().contains("incoming") ||
                    body.contains("কল")
                )
        if (isCallNotif && sbn.notification?.actions != null) {
            val answerAction = sbn.notification.actions.firstOrNull { act ->
                val label = act.title?.toString()?.trim()?.lowercase().orEmpty()
                ANSWER_ACTION_TOKENS.any { label.contains(it) }
            }
            val declineAction = sbn.notification.actions.firstOrNull { act ->
                val label = act.title?.toString()?.trim()?.lowercase().orEmpty()
                DECLINE_ACTION_TOKENS.any { label.contains(it) }
            }
            if (answerAction?.actionIntent != null || declineAction?.actionIntent != null) {
                synchronized(callLock) {
                    latestCall = CachedCall(
                        packageName = pkg,
                        callerName = title.ifBlank { pkg.substringAfterLast('.') },
                        postedAtMs = System.currentTimeMillis(),
                        answerAction = answerAction,
                        declineAction = declineAction
                    )
                }
            }
        }

        synchronized(recentNotifications) {
            if (recentNotifications.size >= MAX_ENTRIES) {
                recentNotifications.removeFirst()
            }
            recentNotifications.addLast(entry)
        }

        if (foundAction != null && foundInput != null && body.isNotBlank()) {
            runCatching { onIncomingMessage?.invoke(entry) }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        synchronized(callLock) {
            if (latestCall?.packageName == pkg) {
                latestCall = null
            }
        }
    }

    companion object {
        private const val MAX_ENTRIES = 25
        private const val CALL_STALE_MS = 45_000L
        private val CALL_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.facebook.orca",
            "com.instagram.android",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.incallui"
        )
        private val ANSWER_ACTION_TOKENS = listOf(
            "answer", "accept", "pick up", "receive", "video", "join", "উত্তর", "গ্রহণ", "রিসিভ"
        )
        private val DECLINE_ACTION_TOKENS = listOf(
            "decline", "reject", "hang up", "end", "dismiss", "কাটো", "প্রত্যাখ্যান"
        )

        data class CachedCall(
            val packageName: String,
            val callerName: String,
            val postedAtMs: Long,
            val answerAction: Notification.Action?,
            val declineAction: Notification.Action?
        )

        private val callLock = Any()
        @Volatile
        private var latestCall: CachedCall? = null

        private val recentNotifications = ArrayDeque<NotifEntry>(MAX_ENTRIES)
        @Volatile
        var onIncomingMessage: ((NotifEntry) -> Unit)? = null

        /** Fast-path answer for WhatsApp, WhatsApp Business, Messenger, Instagram & Cellular calls (works even when locked). */
        fun answerIncomingCall(): Result<String> {
            val call = synchronized(callLock) { latestCall }
                ?: return Result.failure(IllegalStateException("No active incoming call notification."))
            if (System.currentTimeMillis() - call.postedAtMs > CALL_STALE_MS) {
                synchronized(callLock) { latestCall = null }
                return Result.failure(IllegalStateException("Incoming call notification expired."))
            }
            val action = call.answerAction
                ?: return Result.failure(IllegalStateException("No answer button in call notification."))
            return runCatching {
                action.actionIntent.send()
                synchronized(callLock) { latestCall = null }
                "Answered ${call.packageName.substringAfterLast('.')} call from ${call.callerName}."
            }
        }

        fun declineIncomingCall(): Result<String> {
            val call = synchronized(callLock) { latestCall }
                ?: return Result.failure(IllegalStateException("No active incoming call notification."))
            val action = call.declineAction
                ?: return Result.failure(IllegalStateException("No decline button in call notification."))
            return runCatching {
                action.actionIntent.send()
                synchronized(callLock) { latestCall = null }
                "Declined ${call.packageName.substringAfterLast('.')} call from ${call.callerName}."
            }
        }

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

        fun replyToMatching(context: Context, query: String, replyText: String): Result<String> {
            val q = query.trim().lowercase()
            val useLatest = q.isEmpty() || q in setOf("latest", "last", "recent", "take", "oke", "oita", "tar", "him", "her", "them")
            val entry = synchronized(recentNotifications) {
                val all = recentNotifications.toList().asReversed().filter {
                    it.replyAction != null && it.remoteInput != null
                }
                if (useLatest) {
                    all.firstOrNull()
                } else {
                    all.firstOrNull { n ->
                        n.title.lowercase().contains(q) || n.packageName.lowercase().contains(q)
                    } ?: all.firstOrNull()
                }
            } ?: return Result.failure(IllegalStateException("No replyable notification matching '$query' found."))

            return runCatching {
                val action = entry.replyAction ?: return@runCatching "Reply action unavailable."
                val ri = entry.remoteInput ?: return@runCatching "Reply input unavailable."
                val intent = Intent()
                val bundle = Bundle().apply {
                    putCharSequence(ri.resultKey, replyText)
                }
                RemoteInput.addResultsToIntent(arrayOf(ri), intent, bundle)
                action.actionIntent.send(context, 0, intent)
                "Replied to ${entry.title.ifBlank { entry.packageName.substringAfterLast('.') }}."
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
