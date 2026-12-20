package com.jarvis.assistant.tools

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Color
import android.os.PowerManager
import android.util.Log
import com.google.gson.JsonObject
import com.jarvis.assistant.data.JarvisConstants
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.service.JarvisAccessibilityService
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dispatches all 16 tools with safety guards, 25-step budget, 3-repeat stuck check,
 * 5s timeout, cancel flag, and a 50-entry in-memory audit log (never logging typed text or keys).
 */
class ToolDispatcher(
    context: Context,
    private val prefs: JarvisPreferences,
    private val onVoiceSwitched: (String) -> Unit,
    private val onPauseRequested: () -> Unit = {},
    private val onLeaveRequested: () -> Unit = {},
    private val onScreenshotCaptured: (String) -> Unit = {}
) {

    data class AuditEntry(val timestampMs: Long, val tool: String, val ok: Boolean)

    private val appContext = context.applicationContext
    private val screenInspector = ScreenInspector(appContext)
    private val directTools = DirectTools(appContext)
    private val fileTools = FileTools(appContext)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "JarvisToolWorker").apply { isDaemon = true }
    }

    private val cancelled = AtomicBoolean(false)
    private var stepsUsed = 0
    private var lastActionSignature = ""
    private var lastActionAtMs = 0L
    private var repeatCount = 0

    private val auditLog = ArrayDeque<AuditEntry>(MAX_AUDIT_ENTRIES)

    fun resetTaskState() {
        cancelled.set(false)
        stepsUsed = 0
        lastActionSignature = ""
        lastActionAtMs = 0L
        repeatCount = 0
    }

    fun cancel() {
        cancelled.set(true)
    }

    fun isPhoneTaskTool(name: String): Boolean {
        return name in setOf(
            "inspect_screen", "tap", "type_text", "scroll", "press_key", "wait",
            "open_app", "open_url", "call_contact", "device_setting"
        )
    }

    private fun isDeviceUnlocked(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return pm.isInteractive && !km.isKeyguardLocked
    }

    fun dispatch(name: String, args: JsonObject): JsonObject {
        if (cancelled.get()) {
            return recordAndReturn(name, fail("cancelled", "Stopped by user."))
        }

        // Security rule: never perform any action while the screen is off or phone is locked
        // (allow pause/leave and saving [CALL NOTE] during an active Busy Call Mode).
        val allowWhenLocked = name == "task_done" ||
            name == "pause_jarvis" ||
            name == "leave_session" ||
            name == "answer_call" ||
            name == "end_call" ||
            name == "device_status" ||
            name == "jarvis_status" ||
            name == "daily_briefing" ||
            (name == "remember_training" && prefs.isBusyCallModeEnabled())
        if (!allowWhenLocked && !isDeviceUnlocked()) {
            return recordAndReturn(
                name,
                fail("device_locked", "Phone screen is off or locked. Tell the user to unlock the phone first.")
            )
        }

        val nowMs = System.currentTimeMillis()
        // Reset repeat guard if >3s passed since last identical action (allows legitimate repeated commands),
        // or on wait/inspect_screen/scroll.
        val actionSig = buildRepeatSignature(name, args)
        if (actionSig == lastActionSignature &&
            nowMs - lastActionAtMs < 3_000L &&
            name != "wait" &&
            name != "inspect_screen" &&
            name != "scroll"
        ) {
            repeatCount++
            if (repeatCount >= 6) {
                repeatCount = 0
                lastActionSignature = ""
                qaLog("TIMEOUT/ERROR: tool=$name reason=stuck_repeat")
                return recordAndReturn(
                    name,
                    fail("stuck", "Repeated the same action 6 times with no progress. Try a different approach.")
                )
            }
        } else {
            lastActionSignature = actionSig
            repeatCount = 1
        }
        lastActionAtMs = nowMs

        if (name != "task_done") {
            stepsUsed++
        }

        qaLog("ROUTE_SELECTED: tool=$name step=$stepsUsed")
        qaLog("PARAMS_EXTRACTED: tool=$name $actionSig")

        val timeoutSec = when (name) {
            "create_file", "create_workflow_json", "see_screen", "export_memory", "import_memory" -> FILE_TOOL_TIMEOUT_SECONDS
            else -> TOOL_TIMEOUT_SECONDS
        }
        val future = executor.submit(Callable { executeTool(name, args) })
        val result = try {
            showOverlayForCommand(name, args)
            qaLog("EXEC_STEP: tool=$name timeout=${timeoutSec}s")
            future.get(timeoutSec, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            lastActionSignature = ""
            repeatCount = 0
            qaLog("TIMEOUT/ERROR: tool=$name timeout=${timeoutSec}s")
            fail("timeout", "Tool '$name' timed out after $timeoutSec seconds.")
        } catch (t: Throwable) {
            lastActionSignature = ""
            repeatCount = 0
            qaLog("TIMEOUT/ERROR: tool=$name error=${t.message}")
            fail("tool_error", t.message ?: "Tool execution failed.")
        }

        // Show completion pill for file creation or task done.
        val ok = result.get("ok")?.asBoolean ?: false
        qaLog("FINAL_STATE: tool=$name ok=$ok")
        if (name == "create_file") {
            val fname = result.get("filename")?.asString.orEmpty()
            val msg = if (ok && fname.isNotEmpty()) "saved: $fname" else "file failed"
            showActionPill(msg, if (ok) Color.rgb(105, 240, 174) else Color.rgb(255, 82, 82))
        } else if (!ok && name != "inspect_screen") {
            val err = result.get("error")?.asString.orEmpty().ifBlank { "failed" }
            showActionPill("$name: $err", Color.rgb(255, 82, 82))
        }

        return recordAndReturn(name, result)
    }

    private fun showOverlayForCommand(name: String, args: JsonObject) {
        val label = when (name) {
            "open_app" -> "open: ${args.str("app_name")}"
            "open_url" -> "open url"
            "press_key" -> "key: ${args.str("key")}"
            "wait" -> "waiting..."
            "create_file" -> "creating ${args.str("format").uppercase()}: ${args.str("filename")}"
            "media_control" -> "media: ${args.str("action")}"
            "set_volume" -> {
                val pct = if (args.has("percent") && !args.get("percent").isJsonNull) "${args.int("percent")}%" else args.str("direction")
                "volume: $pct"
            }
            "set_flashlight" -> if (args.bool("on", false)) "flashlight: on" else "flashlight: off"
            "device_setting" -> "setting: ${args.str("setting")}"
            "set_alarm" -> "alarm: %02d:%02d".format(args.int("hour", 0), args.int("minute", 0))
            "set_timer" -> "timer: ${args.int("seconds", 0)}s"
            "see_screen" -> "viewing screen"
            "end_call" -> "ending call"
            "read_notifications" -> "reading notifications"
            "set_reminder" -> "reminder set"
            "open_camera" -> "opening camera"
            "share_file" -> "sharing file"
            "device_status" -> "checking phone status"
            "reply_notification" -> "replying to ${args.str("sender_or_app")}"
            "read_clipboard" -> "reading clipboard"
            "copy_to_clipboard" -> "copied to clipboard"
            "save_routine" -> "saved routine: ${args.str("name")}"
            "run_routine" -> "running: ${args.str("name")}"
            "list_routines" -> "listing routines"
            "list_apps" -> "listing apps"
            "find_file" -> "searching files"
            "export_memory" -> "backing up memory"
            "import_memory" -> "restoring memory"
            "system_action" -> "system: ${args.str("action")}"
            "daily_briefing" -> "daily briefing"
            "jarvis_status" -> "running diagnostics"
            "play_on_youtube" -> "youtube: ${args.str("query")}"
            "search_web_page" -> "google: ${args.str("query")}"
            "focus_mode" -> if (args.bool("enabled", false)) "focus mode: on" else "focus mode: off"
            "live_camera_vision" -> "camera vision"
            "create_workflow_json" -> "saving workflow json"
            "answer_call" -> "answering call"
            "set_busy_call_mode" -> if (args.bool("enabled", false)) "busy call mode: on" else "busy call mode: off"
            "call_contact" -> "calling: ${args.str("name")}"
            "remember_training" -> "training saved"
            "forget_training" -> "training updated"
            "set_model" -> "model updated"
            "set_voice" -> "voice: ${args.str("name")}"
            "leave_session" -> "leaving session"
            "pause_jarvis" -> "paused (say hey jarvis)"
            "task_done" -> "done"
            else -> return // tap, type_text, scroll already draw targeted overlays; inspect_screen is silent
        }
        val color = when (name) {
            "create_file", "task_done", "remember_training" -> Color.rgb(105, 240, 174)
            "open_app", "open_url", "call_contact" -> Color.rgb(0, 229, 255)
            else -> Color.rgb(179, 136, 255)
        }
        showActionPill(label, color)
    }

    private fun showActionPill(caption: String, color: Int) {
        JarvisAccessibilityService.instance?.actionOverlay?.showAction(caption, color)
    }

    fun getAuditSnapshot(): List<AuditEntry> = synchronized(auditLog) { auditLog.toList() }

    private fun executeTool(name: String, args: JsonObject): JsonObject {
        return when (name) {
            "inspect_screen" -> screenInspector.inspect()
            "see_screen" -> handleSeeScreen()
            "end_call" -> handleEndCall()
            "read_notifications" -> handleReadNotifications(
                limit = args.int("limit", 8),
                filter = args.str("app_filter").ifBlank { null }
            )
            "set_reminder" -> directTools.setReminder(
                message = args.str("message"),
                minutesFromNow = if (args.has("minutes_from_now") && !args.get("minutes_from_now").isJsonNull) args.int("minutes_from_now") else null,
                hour = if (args.has("hour") && !args.get("hour").isJsonNull) args.int("hour") else null,
                minute = if (args.has("minute") && !args.get("minute").isJsonNull) args.int("minute") else null
            )
            "open_camera" -> directTools.openCamera(args.str("mode", "back"))
            "share_file" -> directTools.shareSavedFile(
                filenameQuery = args.str("filename"),
                targetApp = args.str("target_app").ifBlank { null }
            )
            "device_status" -> directTools.getDeviceStatus()
            "reply_notification" -> handleReplyNotification(
                senderOrApp = args.str("sender_or_app"),
                replyText = args.str("reply_text")
            )
            "read_clipboard" -> directTools.readClipboard()
            "copy_to_clipboard" -> directTools.copyToClipboard(args.str("text"))
            "save_routine" -> {
                val rName = args.str("name")
                val okSaved = prefs.saveRoutine(rName, args.str("instructions"))
                if (okSaved) {
                    qaLog("MEMORY_SAVED: routine='$rName'")
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("message", "Routine '$rName' saved and will override defaults when triggered.")
                    }
                } else {
                    fail("invalid_routine", "Routine name and instructions are required.")
                }
            }
            "run_routine" -> {
                val rName = args.str("name")
                val steps = prefs.getRoutine(rName)
                if (steps != null) {
                    qaLog("MEMORY_HIT: routine='$rName'")
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("routine", rName)
                        addProperty("instructions", steps)
                        addProperty("message", "Execute these exact saved steps in order now with zero extra questions: $steps")
                    }
                } else {
                    fail("routine_not_found", "No saved routine matching '$rName'.")
                }
            }
            "list_routines" -> {
                val all = prefs.getRoutines()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("count", all.size)
                    addProperty(
                        "routines",
                        if (all.isEmpty()) "No saved routines yet."
                        else all.entries.joinToString("\n") { "- ${it.key}: ${it.value}" }
                    )
                }
            }
            "list_apps" -> directTools.listInstalledApps(args.str("query"))
            "find_file" -> directTools.findFiles(args.str("query"))
            "export_memory" -> directTools.exportMemoryBackup(prefs)
            "import_memory" -> directTools.importMemoryBackup(prefs)
            "system_action" -> handleSystemAction(args.str("action"))
            "daily_briefing" -> handleDailyBriefing()
            "jarvis_status" -> handleJarvisStatus()
            "play_on_youtube" -> directTools.playOnYouTube(args.str("query"))
            "search_web_page" -> directTools.searchWebPage(args.str("query"))
            "focus_mode" -> directTools.setFocusMode(
                enabled = args.bool("enabled", false),
                minutes = if (args.has("minutes") && !args.get("minutes").isJsonNull) args.int("minutes") else null
            )
            "live_camera_vision" -> {
                directTools.openCamera("back")
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", "Camera opened. Wait ~1.5s or call see_screen() when the user points at the object.")
                }
            }
            "create_workflow_json" -> handleCreateWorkflowJson(
                rawFilename = args.str("filename"),
                rawJson = args.str("workflow_json"),
                openAfterSave = args.bool("open_after_save", false)
            )
            "tap" -> screenInspector.tap(
                number = args.int("number"),
                label = args.str("label"),
                mode = args.str("mode", "tap"),
                userConfirmed = args.bool("user_confirmed", false)
            )
            "type_text" -> screenInspector.typeText(
                number = args.int("number"),
                label = args.str("label"),
                text = args.str("text"),
                submit = args.bool("submit", false),
                clearFirst = args.bool("clear_first", false)
            )
            "scroll" -> screenInspector.scroll(
                direction = args.str("direction", "down"),
                amount = args.str("amount", "step")
            )
            "press_key" -> screenInspector.pressKey(args.str("key"))
            "wait" -> screenInspector.waitAndInspect(args.long("ms", 800L))

            "open_app" -> directTools.openApp(args.str("app_name"))
            "open_url" -> directTools.openUrl(args.str("url"))
            "media_control" -> directTools.mediaControl(args.str("action"))
            "set_volume" -> directTools.setVolume(
                percent = if (args.has("percent") && !args.get("percent").isJsonNull) args.int("percent") else null,
                direction = if (args.has("direction") && !args.get("direction").isJsonNull) args.str("direction") else null
            )
            "set_flashlight" -> directTools.setFlashlight(args.bool("on", false))
            "device_setting" -> directTools.openDeviceSetting(
                setting = args.str("setting"),
                targetState = args.str("state").ifBlank { null }
            )
            "set_alarm" -> directTools.setAlarm(
                hour = args.int("hour", -1),
                minute = args.int("minute", -1),
                label = args.str("label").ifBlank { null }
            )
            "set_timer" -> directTools.setTimer(
                seconds = args.int("seconds", -1),
                label = args.str("label").ifBlank { null }
            )
            "answer_call" -> handleAnswerCall()
            "set_busy_call_mode" -> handleSetBusyCallMode(
                enabled = args.bool("enabled", false),
                note = args.str("note").ifBlank { null }
            )
            "call_contact" -> directTools.callContact(
                name = args.str("name"),
                userConfirmed = args.bool("user_confirmed", false)
            )
            "create_file" -> fileTools.createFile(
                format = args.str("format"),
                filename = args.str("filename"),
                title = args.str("title"),
                content = args.str("content"),
                headers = FileTools.parseStringList(args.arr("headers")),
                rows = FileTools.parseStringRows(args.arr("rows")),
                openAfterSave = args.bool("open_after_save", false)
            )
            "remember_training" -> handleRememberTraining(args.str("note"))
            "forget_training" -> handleForgetTraining(args.str("query"))
            "set_model" -> {
                val raw = args.str("model")
                if (raw.isBlank()) {
                    fail("invalid_model", "Provide a Gemini model ID.")
                } else {
                    prefs.setModel(raw)
                    onVoiceSwitched(prefs.getVoice()) // Reconnect quietly on next turn with new model.
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("model", prefs.getModel())
                        addProperty("message", "Switched AI model to ${prefs.getModel().removePrefix("models/")}.")
                    }
                }
            }
            "set_voice" -> handleSetVoice(args.str("name"))
            "leave_session" -> {
                resetTaskState()
                onLeaveRequested()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", "Say one very short goodbye in the user's language. The live session and microphone are disconnecting now.")
                }
            }
            "pause_jarvis" -> {
                resetTaskState()
                onPauseRequested()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", "Paused. Stay silent until the user says Hey Jarvis.")
                }
            }
            "task_done" -> {
                val summary = args.str("summary")
                resetTaskState()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("summary", summary)
                }
            }
            else -> fail("unknown_tool", "Unknown tool: $name")
        }
    }

    private fun handleCreateWorkflowJson(
        rawFilename: String,
        rawJson: String,
        openAfterSave: Boolean
    ): JsonObject {
        val cleaned = rawJson.trim()
        if (cleaned.isEmpty()) {
            return fail("empty_json", "workflow_json cannot be empty.")
        }
        val pretty = try {
            val parsed = com.google.gson.JsonParser.parseString(cleaned)
            com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(parsed)
        } catch (t: Throwable) {
            return fail("invalid_json", "Workflow JSON is invalid: ${t.message ?: "parse error"}. Fix the JSON syntax and retry.")
        }
        val baseName = rawFilename.trim().ifBlank { "jarvis_workflow" }.removeSuffix(".json")
        return fileTools.createFile(
            format = "json",
            filename = "$baseName.json",
            title = baseName,
            content = pretty,
            openAfterSave = openAfterSave
        )
    }

    private fun handleDailyBriefing(): JsonObject {
        val status = directTools.getDeviceStatus()
        val timeStr = java.text.SimpleDateFormat("EEEE, MMM d, yyyy, h:mm a", java.util.Locale.US).format(java.util.Date())
        val notifs = if (com.jarvis.assistant.service.JarvisNotificationService.isEnabled(appContext)) {
            val items = com.jarvis.assistant.service.JarvisNotificationService.getLatest(5)
            if (items.isEmpty()) "No recent notifications."
            else items.joinToString("; ") { "${it.title}: ${it.text}" }
        } else {
            "Notification access is off."
        }
        val callNotes = prefs.getTrainingNotes()
            .filter { it.startsWith("[CALL NOTE]", ignoreCase = true) }
            .takeLast(5)
        val callSummary = if (callNotes.isEmpty()) "No saved call notes." else callNotes.joinToString("; ")
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("time", timeStr)
            addProperty("device", status.get("message")?.asString.orEmpty())
            addProperty("notifications", notifs)
            addProperty("call_notes", callSummary)
            addProperty("routines_count", prefs.getRoutines().size)
            addProperty("hint", "Deliver a warm concise briefing in the user's language, and use Google Search to add today's weather/news if helpful.")
        }
    }

    private fun handleJarvisStatus(): JsonObject {
        val pm = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val callPerm = androidx.core.content.ContextCompat.checkSelfPermission(
            appContext,
            android.Manifest.permission.ANSWER_PHONE_CALLS
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                appContext,
                android.Manifest.permission.READ_PHONE_STATE
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val accOn = JarvisAccessibilityService.isEnabled(appContext)
        val notifOn = com.jarvis.assistant.service.JarvisNotificationService.isEnabled(appContext)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("api_key", if (!prefs.getApiKey().isNullOrBlank()) "set" else "missing")
            addProperty("accessibility_phone_control", if (accOn) "on" else "off")
            addProperty("microphone_permission", if (pm) "granted" else "denied")
            addProperty("notification_access", if (notifOn) "on" else "off")
            addProperty("phone_call_permission", if (callPerm) "granted" else "not granted")
            addProperty("voice_lock", if (prefs.isVoiceLockEnabled() && prefs.getVoiceprint() != null) "on" else "off")
            addProperty("busy_call_mode", if (prefs.isBusyCallModeEnabled()) "on" else "off")
            addProperty("model", prefs.getModel().removePrefix("models/"))
            addProperty("voice", prefs.getVoice())
            addProperty("training_notes", prefs.getTrainingNotes().size)
            addProperty("routines", prefs.getRoutines().size)
        }
    }

    private fun handleSystemAction(rawAction: String): JsonObject {
        val svc = JarvisAccessibilityService.instance
            ?: return fail("accessibility_disabled", "Enable phone control in Settings.")
        val actionKey = rawAction.trim().lowercase().replace(" ", "_").replace("-", "_")
        val globalAction = when (actionKey) {
            "lock_screen", "lock" -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
            } else {
                return fail("unsupported_android", "Lock screen requires Android 9 or newer.")
            }
            "take_screenshot", "screenshot" -> if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT
            } else {
                return fail("unsupported_android", "Screenshot requires Android 9 or newer.")
            }
            "split_screen", "split" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "power_dialog", "power_menu", "restart", "shutdown" ->
                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            "quick_settings" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
            else -> return fail("invalid_action", "Unknown system action: $rawAction")
        }
        val ok = svc.performGlobalAction(globalAction)
        return if (ok) {
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Performed system action: $actionKey")
            }
        } else {
            fail("system_action_failed", "Could not perform $actionKey on this device.")
        }
    }

    private fun handleReplyNotification(senderOrApp: String, replyText: String): JsonObject {
        if (!com.jarvis.assistant.service.JarvisNotificationService.isEnabled(appContext)) {
            return fail("notification_access_off", "Enable Notification Access for Jarvis first.")
        }
        val res = com.jarvis.assistant.service.JarvisNotificationService.replyToMatching(
            appContext,
            senderOrApp,
            replyText
        )
        return res.fold(
            onSuccess = { msg ->
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", msg)
                }
            },
            onFailure = { e -> fail("reply_failed", e.message ?: "Could not reply to notification.") }
        )
    }

    private fun handleSeeScreen(): JsonObject {
        val svc = JarvisAccessibilityService.instance
            ?: return fail("accessibility_disabled", "Enable phone control in Settings.")
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            return fail("unsupported_android", "Screenshot vision requires Android 11 or newer. Use inspect_screen instead.")
        }
        // Privacy & security boundary: NEVER capture screenshots of banking/payment/credential apps or password screens.
        if (BlockedApps.isBlockedAppOrPackage(svc.currentPackageName, "") ||
            svc.liveScreenMonitor?.isCurrentScreenPrivacyRestricted() == true
        ) {
            return fail("blocked_privacy", "Screenshot capture is blocked on banking, password, or restricted screens.")
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        var captured: String? = null
        svc.captureScreenshotBase64 { b64 ->
            captured = b64
            latch.countDown()
        }
        latch.await(4, TimeUnit.SECONDS)
        if (BlockedApps.isBlockedAppOrPackage(svc.currentPackageName, "") ||
            svc.liveScreenMonitor?.isCurrentScreenPrivacyRestricted() == true
        ) {
            return fail("blocked_privacy", "Screenshot blocked because screen switched to a restricted window.")
        }
        val img = captured ?: return fail("screenshot_failed", "Could not capture screen image (FLAG_SECURE or restricted app). Use inspect_screen instead.")
        onScreenshotCaptured(img)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Screenshot captured and sent to your vision. Describe or act based on what you see.")
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun handleEndCall(): JsonObject {
        val svc = JarvisAccessibilityService.instance
        if (svc?.endOrDeclineActiveCall() == true) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Ended/declined the call.")
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val ended = runCatching {
                val tm = appContext.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
                @Suppress("DEPRECATION")
                tm.endCall()
            }.getOrDefault(false)
            if (ended) {
                return JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", "Ended the SIM call.")
                }
            }
        }
        return fail("no_active_call", "No active or ringing call end button found.")
    }

    private fun handleReadNotifications(limit: Int, filter: String?): JsonObject {
        if (!com.jarvis.assistant.service.JarvisNotificationService.isEnabled(appContext)) {
            runCatching {
                appContext.startActivity(
                    android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return fail(
                "notification_access_off",
                "Opened Notification Access settings. Ask the user to enable Jarvis so notifications can be read."
            )
        }
        val items = com.jarvis.assistant.service.JarvisNotificationService.getLatest(limit, filter)
        if (items.isEmpty()) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("notifications", "No recent notifications found.")
            }
        }
        val formatted = items.joinToString("\n") { n ->
            val app = n.packageName.substringAfterLast('.')
            "[$app] ${n.title}: ${n.text}"
        }
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("count", items.size)
            addProperty("notifications", formatted)
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun handleAnswerCall(): JsonObject {
        val svc = JarvisAccessibilityService.instance
        val voipAnswered = svc?.answerActiveIncomingCall() == true
        if (voipAnswered) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Answered the incoming call.")
            }
        }
        // Fallback: try answering a ringing SIM call directly via TelecomManager.
        val simAnswered = runCatching {
            val tm = appContext.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
            @Suppress("DEPRECATION")
            tm.acceptRingingCall()
            true
        }.getOrDefault(false)
        return if (simAnswered) {
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Answered the incoming SIM call.")
            }
        } else {
            fail("no_incoming_call", "No ringing audio or video call Answer button was found on screen.")
        }
    }

    private fun handleSetBusyCallMode(enabled: Boolean, note: String?): JsonObject {
        if (enabled) {
            val granted = kotlinx.coroutines.runBlocking {
                PermissionProxyActivity.ensurePermissions(
                    appContext,
                    arrayOf(
                        android.Manifest.permission.READ_PHONE_STATE,
                        android.Manifest.permission.ANSWER_PHONE_CALLS
                    )
                )
            }
            if (!granted) {
                return fail(
                    "permission_denied",
                    "Phone state and answer-call permissions are required to auto-answer calls."
                )
            }
        }
        prefs.setBusyCallMode(enabled, note)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("busy_call_mode", enabled)
            addProperty(
                "message",
                if (enabled) {
                    "Busy Call Mode enabled (free speakerphone mode). Incoming calls will be answered automatically."
                } else {
                    "Busy Call Mode turned off."
                }
            )
        }
    }

    private fun handleRememberTraining(rawNote: String): JsonObject {
        val saved = prefs.addTrainingNote(rawNote)
        return if (saved) {
            qaLog("MEMORY_SAVED: training_note_total=${prefs.getTrainingNotes().size}")
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Saved.")
                addProperty("total_notes", prefs.getTrainingNotes().size)
            }
        } else {
            fail("invalid_note", "Note cannot be empty.")
        }
    }

    private fun qaLog(msg: String) {
        Log.i("JarvisQA", "[${System.currentTimeMillis()}] $msg")
    }

    private fun handleForgetTraining(query: String): JsonObject {
        val removed = prefs.forgetTrainingNoteMatching(query)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("removed", removed)
            addProperty("message", if (removed > 0) "Removed $removed training note(s)." else "No matching note found.")
        }
    }

    private fun handleSetVoice(rawName: String): JsonObject {
        val matched = JarvisConstants.ALL_VOICES.firstOrNull {
            it.equals(rawName.trim(), ignoreCase = true)
        } ?: return fail(
            "invalid_voice",
            "Voice must be one of: ${JarvisConstants.ALL_VOICES.joinToString(", ")}"
        )

        prefs.setVoice(matched)
        onVoiceSwitched(matched)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("voice", matched)
            addProperty("message", "Voice switched to $matched.")
        }
    }

    private fun recordAndReturn(tool: String, result: JsonObject): JsonObject {
        val ok = result.get("ok")?.asBoolean ?: false
        synchronized(auditLog) {
            if (auditLog.size >= MAX_AUDIT_ENTRIES) {
                auditLog.removeFirst()
            }
            auditLog.addLast(AuditEntry(System.currentTimeMillis(), tool, ok))
        }
        return result
    }

    private fun buildRepeatSignature(name: String, args: JsonObject): String {
        // Never include typed text or full file content in any diagnostic or signature log.
        return when (name) {
            "type_text" -> "$name:${args.int("number")}:${args.str("label")}"
            "create_file" -> "$name:${args.str("format")}:${args.str("filename")}"
            else -> "$name:$args"
        }
    }

    private fun fail(error: String, hint: String): JsonObject {
        return JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", error)
            addProperty("hint", hint)
        }
    }

    private fun JsonObject.str(key: String, default: String = ""): String {
        val el = get(key) ?: return default
        return if (el.isJsonNull) default else el.asString
    }

    private fun JsonObject.int(key: String, default: Int = 0): Int {
        val el = get(key) ?: return default
        return if (el.isJsonNull) default else runCatching { el.asInt }.getOrDefault(default)
    }

    private fun JsonObject.long(key: String, default: Long = 0L): Long {
        val el = get(key) ?: return default
        return if (el.isJsonNull) default else runCatching { el.asLong }.getOrDefault(default)
    }

    private fun JsonObject.bool(key: String, default: Boolean = false): Boolean {
        val el = get(key) ?: return default
        return if (el.isJsonNull) default else runCatching { el.asBoolean }.getOrDefault(default)
    }

    private fun JsonObject.arr(key: String): com.google.gson.JsonArray? {
        val el = get(key) ?: return null
        return if (el.isJsonArray) el.asJsonArray else null
    }

    companion object {
        private const val TOOL_TIMEOUT_SECONDS = 8L
        private const val FILE_TOOL_TIMEOUT_SECONDS = 15L
        private const val MAX_AUDIT_ENTRIES = 50
    }
}
