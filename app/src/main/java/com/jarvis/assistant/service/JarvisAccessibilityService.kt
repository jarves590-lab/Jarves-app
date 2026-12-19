package com.jarvis.assistant.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Accessibility service backing ScreenInspector and screen-control tools on a dedicated HandlerThread.
 */
class JarvisAccessibilityService : AccessibilityService() {

    private var handlerThread: HandlerThread? = null
    private var serviceHandler: Handler? = null
    var actionOverlay: ActionOverlay? = null
        private set

    @Volatile
    var currentPackageName: String = ""
        private set

    @Volatile
    var lastScreenChangeMs: Long = 0L
        private set

    @Volatile
    private var lastVoipAutoAnswerMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        val thread = HandlerThread("JarvisAccessibilityThread").apply { start() }
        handlerThread = thread
        serviceHandler = Handler(thread.looper)
        actionOverlay = ActionOverlay(this)
        instance = this
        // Capture current foreground app immediately when monitoring starts.
        serviceHandler?.post {
            runCatching {
                rootInActiveWindow?.packageName?.toString()?.let { pkg ->
                    currentPackageName = pkg
                    lastScreenChangeMs = System.currentTimeMillis()
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank()) {
            currentPackageName = pkg
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            lastScreenChangeMs = System.currentTimeMillis()
            maybeAutoAnswerVoipCall(pkg)
        }
    }

    /**
     * Immediately answers an active incoming audio or video call (WhatsApp, Messenger,
     * Telegram, IMO, Instagram, or SIM call heads-up notification) when commanded by the user.
     */
    fun answerActiveIncomingCall(): Boolean {
        // 1. Check all interactive windows (covers both full-screen call UI and heads-up banner).
        runCatching {
            val roots = ArrayList<AccessibilityNodeInfo>()
            rootInActiveWindow?.let { roots.add(it) }
            for (win in windows) {
                win.root?.let { r ->
                    if (roots.none { it == r }) roots.add(r)
                }
            }
            for (root in roots) {
                val answerBtn = findAnswerButton(root)
                if (answerBtn != null && answerBtn.isEnabled && answerBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    lastVoipAutoAnswerMs = System.currentTimeMillis()
                    return true
                }
            }
        }
        return false
    }

    /**
     * While Busy Call Mode is enabled, automatically answers incoming WhatsApp, Messenger,
     * Telegram, IMO, or Instagram calls when a verified incoming-call screen appears.
     */
    private fun maybeAutoAnswerVoipCall(pkg: String?) {
        if (pkg.isNullOrBlank() || pkg !in VOIP_CALL_PACKAGES) return
        val controller = JarvisController.getInstance(applicationContext)
        if (!controller.prefs.isBusyCallModeEnabled()) return

        val now = System.currentTimeMillis()
        if (now - lastVoipAutoAnswerMs < VOIP_ANSWER_COOLDOWN_MS) return

        serviceHandler?.post {
            runCatching {
                val root = rootInActiveWindow ?: return@post
                if (root.packageName?.toString() !in VOIP_CALL_PACKAGES) return@post

                // Collect visible text/descriptions to confirm this is genuinely an incoming call screen.
                val hasRingingCue = treeContainsAny(root, INCOMING_CALL_CUES)
                if (!hasRingingCue) return@post

                val answerBtn = findAnswerButton(root) ?: return@post
                if (!answerBtn.isEnabled) return@post

                val clicked = answerBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) {
                    lastVoipAutoAnswerMs = System.currentTimeMillis()
                    controller.onVoipCallAnsweredWhileBusy()
                }
            }
        }
    }

    private fun treeContainsAny(node: AccessibilityNodeInfo?, keywords: List<String>): Boolean {
        if (node == null || !node.isVisibleToUser) return false
        val txt = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        if (keywords.any { txt.contains(it) || desc.contains(it) }) return true
        for (i in 0 until node.childCount) {
            if (treeContainsAny(node.getChild(i), keywords)) return true
        }
        return false
    }

    private fun findAnswerButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        val txt = node.text?.toString()?.lowercase()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase()?.trim().orEmpty()
        val id = node.viewIdResourceName?.lowercase().orEmpty()

        val matchesAnswer = ANSWER_BUTTON_LABELS.any { label ->
            txt == label || desc == label || desc.startsWith("$label ")
        } || id.endsWith(":id/answer_btn") || id.endsWith(":id/accept_call_button") || id.endsWith(":id/call_answer_btn")

        if (matchesAnswer) {
            var cur: AccessibilityNodeInfo? = node
            var depth = 0
            while (cur != null && depth < 3) {
                if (cur.isClickable) return cur
                cur = cur.parent
                depth++
            }
            return node
        }

        for (i in 0 until node.childCount) {
            val found = findAnswerButton(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {
        // Nothing ongoing to interrupt.
    }

    override fun onDestroy() {
        super.onDestroy()
        actionOverlay?.clear()
        actionOverlay = null
        if (instance === this) {
            instance = null
        }
        handlerThread?.quitSafely()
        handlerThread = null
        serviceHandler = null
    }

    fun getInspectorHandler(): Handler? = serviceHandler

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null
            private set

        private val VOIP_CALL_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.facebook.orca",
            "com.facebook.mlite",
            "org.telegram.messenger",
            "com.imo.android.imoim",
            "com.instagram.android"
        )

        private val INCOMING_CALL_CUES = listOf(
            "incoming",
            "voice call",
            "video call",
            "audio call",
            "decline",
            "reject",
            "is calling"
        )

        private val ANSWER_BUTTON_LABELS = listOf(
            "answer",
            "accept",
            "pick up",
            "receive",
            "answer call",
            "accept call",
            "answer video",
            "accept video",
            "join call"
        )

        private const val VOIP_ANSWER_COOLDOWN_MS = 10_000L

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val expected = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
        }
    }
}
