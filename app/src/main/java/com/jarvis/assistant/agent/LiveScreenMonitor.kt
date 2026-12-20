package com.jarvis.assistant.agent

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.service.JarvisAccessibilityService
import com.jarvis.assistant.tools.BlockedApps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Event-driven continuous screen monitor (debounced 120 ms) + privacy-filtered ~1 FPS
 * visual frame streamer while phone tasks run. Never captures BlockedApps, password screens,
 * lock screen, or FLAG_SECURE windows.
 */
class LiveScreenMonitor(
    private val service: JarvisAccessibilityService,
    private val prefs: JarvisPreferences
) {

    data class LiveScreenState(
        val packageName: String = "",
        val activityOrTitle: String = "",
        val treeHash: String = "",
        val timestampMs: Long = 0L,
        val lastEventType: Int = 0,
        val hasDialogOrPopup: Boolean = false,
        val hasPermissionPrompt: Boolean = false,
        val hasSpinner: Boolean = false,
        val hasErrorToast: Boolean = false,
        val keyboardOpen: Boolean = false,
        val hasPasswordNode: Boolean = false,
        val scrollableAbove: Boolean = false,
        val scrollableBelow: Boolean = false,
        val isRestrictedPrivacy: Boolean = false,
        val visibleLabels: List<String> = emptyList()
    )

    private val appContext = service.applicationContext
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val stateLock = java.lang.Object()
    @Volatile
    private var currentState = LiveScreenState()
    @Volatile
    private var lastToastText = ""
    @Volatile
    private var lastToastAtMs = 0L
    @Volatile
    private var debouncePending = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frameChannel = Channel<String>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var feedLoopJob: Job? = null
    private var senderJob: Job? = null

    val framesSentCount = AtomicInteger(0)
    val framesMaskedOrSkipped = AtomicInteger(0)
    val lastChangeLatencyMs = AtomicLong(0L)

    private val refreshRunnable = Runnable {
        debouncePending = false
        recomputeLiveState()
    }

    fun onAccessibilityEvent(event: AccessibilityEvent, workerHandler: Handler?) {
        if (!prefs.isLiveMonitoringEnabled()) return
        val eventTime = SystemClock.elapsedRealtime()
        if (event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            event.className?.toString()?.contains("Toast", ignoreCase = true) == true
        ) {
            val txt = event.text.joinToString(" ").trim()
            if (txt.isNotEmpty()) {
                lastToastText = txt.take(120)
                lastToastAtMs = eventTime
            }
        }

        val pkg = event.packageName?.toString().orEmpty()
        val cls = event.className?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && cls.isNotEmpty()) {
            synchronized(stateLock) {
                currentState = currentState.copy(
                    packageName = pkg.ifBlank { currentState.packageName },
                    activityOrTitle = cls,
                    lastEventType = event.eventType,
                    timestampMs = System.currentTimeMillis()
                )
                stateLock.notifyAll()
            }
        }

        if (workerHandler != null) {
            if (!debouncePending) {
                debouncePending = true
                workerHandler.postDelayed(refreshRunnable, DEBOUNCE_MS)
            }
        } else {
            recomputeLiveState(event.eventType)
        }
    }

    fun latestState(): LiveScreenState = currentState

    fun forceRefreshNow(): LiveScreenState {
        recomputeLiveState(currentState.lastEventType)
        return currentState
    }

    /**
     * Event-driven settle wait: detects screen change well within < 500 ms and returns
     * as soon as the node-tree hash stabilizes for `quietWindowMs`.
     */
    fun awaitScreenSettle(
        previousHash: String,
        maxWaitMs: Long = 1_100L,
        quietWindowMs: Long = 170L
    ): LiveScreenState {
        val start = SystemClock.elapsedRealtime()
        var firstChangeDetected = false
        var lastHash = currentState.treeHash
        var stableSince = start

        synchronized(stateLock) {
            while (true) {
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - start
                if (elapsed >= maxWaitMs) break

                val cur = currentState
                if (!firstChangeDetected && cur.treeHash.isNotEmpty() && cur.treeHash != previousHash) {
                    firstChangeDetected = true
                    lastChangeLatencyMs.set(elapsed)
                }
                if (cur.treeHash != lastHash) {
                    lastHash = cur.treeHash
                    stableSince = now
                } else if (firstChangeDetected && !cur.hasSpinner && now - stableSince >= quietWindowMs) {
                    break
                } else if (!firstChangeDetected && elapsed >= 340L && now - stableSince >= quietWindowMs) {
                    break
                }

                val waitSlice = minOf(80L, (maxWaitMs - elapsed).coerceAtLeast(15L))
                runCatching { stateLock.wait(waitSlice) }
            }
        }
        return forceRefreshNow()
    }

    /**
     * Starts ~1 FPS downscaled visual feed while a phone task is active. Automatically stops when idle.
     */
    fun startVisualFeed(onSafeFrameReady: (String) -> Unit) {
        if (!prefs.isLiveMonitoringEnabled()) return
        stopVisualFeed()

        senderJob = scope.launch {
            for (b64 in frameChannel) {
                onSafeFrameReady(b64)
            }
        }

        feedLoopJob = scope.launch {
            while (isActive && prefs.isLiveMonitoringEnabled()) {
                capturePrivacySafeFrameOnce()
                delay(1_000L)
            }
        }
    }

    fun triggerPostActionFrame() {
        if (!prefs.isLiveMonitoringEnabled() || feedLoopJob == null) return
        scope.launch {
            capturePrivacySafeFrameOnce()
        }
    }

    fun stopVisualFeed() {
        feedLoopJob?.cancel()
        feedLoopJob = null
        senderJob?.cancel()
        senderJob = null
    }

    fun shutdown() {
        stopVisualFeed()
        runCatching { scope.cancel() }
    }

    fun isCurrentScreenPrivacyRestricted(): Boolean {
        if (!isDeviceUnlocked()) return true
        val st = currentState
        return st.isRestrictedPrivacy ||
            st.hasPasswordNode ||
            BlockedApps.isBlockedAppOrPackage(st.packageName, "")
    }

    private fun capturePrivacySafeFrameOnce() {
        val state = forceRefreshNow()
        if (!isDeviceUnlocked() ||
            state.isRestrictedPrivacy ||
            state.hasPasswordNode ||
            BlockedApps.isBlockedAppOrPackage(state.packageName, "")
        ) {
            framesMaskedOrSkipped.incrementAndGet()
            return
        }
        service.captureScreenshotBase64 { b64 ->
            if (b64.isNullOrBlank() || isCurrentScreenPrivacyRestricted()) {
                // Null also occurs automatically on FLAG_SECURE windows.
                framesMaskedOrSkipped.incrementAndGet()
            } else {
                if (frameChannel.trySend(b64).isSuccess) {
                    framesSentCount.incrementAndGet()
                }
            }
        }
    }

    private fun recomputeLiveState(eventType: Int = currentState.lastEventType) {
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return
        val pkg = root.packageName?.toString().orEmpty()

        var keyboardOpen = false
        var windowCount = 0
        runCatching {
            val wins = service.windows
            windowCount = wins.count { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            keyboardOpen = wins.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }

        val isPermissionPkg = pkg.contains("permissioncontroller", ignoreCase = true) ||
            pkg == "com.android.packageinstaller"

        var hasSpinner = false
        var hasPassword = false
        var hasDialogCue = windowCount > 1
        var scrollAbove = false
        var scrollBelow = false
        val labels = ArrayList<String>(48)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(pkg.toByteArray())

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18 || labels.size >= 80) return
            if (!node.isVisibleToUser) return
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("ProgressBar", ignoreCase = true)) hasSpinner = true
            if (cls.contains("Dialog", ignoreCase = true) || cls.contains("AlertDialog", ignoreCase = true)) {
                hasDialogCue = true
            }
            if (node.isPassword) hasPassword = true
            if (node.isScrollable) {
                if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }) scrollAbove = true
                if (node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }) scrollBelow = true
            }
            val txt = (node.text?.toString() ?: node.contentDescription?.toString()).orEmpty().trim()
            if (txt.isNotEmpty()) {
                val clean = txt.replace('\n', ' ').take(60)
                if (labels.size < 48) labels.add(clean)
                digest.update("|".toByteArray())
                digest.update(clean.toByteArray())
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)

        val hash = digest.digest().take(8).joinToString("") { "%02x".format(it) }
        val blocked = !isDeviceUnlocked() ||
            hasPassword ||
            BlockedApps.isBlockedAppOrPackage(pkg, "")
        val recentErrorToast = (SystemClock.elapsedRealtime() - lastToastAtMs < 4_000L) &&
            ERROR_TOAST_KEYWORDS.any { lastToastText.lowercase().contains(it) }
        val permissionTextCue = isPermissionPkg || labels.any { lbl ->
            val l = lbl.lowercase()
            l.contains("allow ") && (l.contains("access") || l.contains("while using the app") || l.contains("only this time"))
        }

        val nextState = LiveScreenState(
            packageName = pkg,
            activityOrTitle = currentState.activityOrTitle.ifBlank { labels.firstOrNull().orEmpty() },
            treeHash = hash,
            timestampMs = System.currentTimeMillis(),
            lastEventType = eventType,
            hasDialogOrPopup = hasDialogCue,
            hasPermissionPrompt = permissionTextCue,
            hasSpinner = hasSpinner,
            hasErrorToast = recentErrorToast,
            keyboardOpen = keyboardOpen,
            hasPasswordNode = hasPassword,
            scrollableAbove = scrollAbove,
            scrollableBelow = scrollBelow,
            isRestrictedPrivacy = blocked,
            visibleLabels = labels
        )

        synchronized(stateLock) {
            currentState = nextState
            stateLock.notifyAll()
        }
    }

    private fun isDeviceUnlocked(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return pm.isInteractive && !km.isKeyguardLocked
    }

    companion object {
        private const val DEBOUNCE_MS = 120L
        private val ERROR_TOAST_KEYWORDS = listOf(
            "no internet", "offline", "network error", "connection failed",
            "timed out", "couldn't connect", "try again", "storage full"
        )
    }
}
