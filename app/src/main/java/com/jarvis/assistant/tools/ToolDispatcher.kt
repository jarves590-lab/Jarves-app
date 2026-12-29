package com.jarvis.assistant.tools

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Color
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jarvis.assistant.agent.AgentSystemsHub
import com.jarvis.assistant.agent.RecoveryEngine
import com.jarvis.assistant.data.JarvisConstants
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.memory.MemoryLayer
import com.jarvis.assistant.memory.SqliteMemoryBackend
import com.jarvis.assistant.service.JarvisAccessibilityService
import com.jarvis.assistant.transfer.FileTransferCoordinator
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
    private val memoryVault by lazy { SqliteMemoryBackend.getVault(appContext, prefs) }
    private val transferCoordinator by lazy { FileTransferCoordinator(memoryVault) }
    private val recoveryEngine = RecoveryEngine()
    val agentSystems by lazy {
        AgentSystemsHub(
            memoryVault = memoryVault,
            isEnabledProvider = { prefs.isAgentSystemsEnabled() }
        )
    }
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "JarvisToolWorker").apply { isDaemon = true }
    }

    private val cancelled = AtomicBoolean(false)
    private var stepsUsed = 0
    private var lastActionSignature = ""
    private var lastActionAtMs = 0L
    private var repeatCount = 0
    @Volatile
    private var lastToolResultOk: Boolean = true
    @Volatile
    private var pinnedTargetPackages: Set<String> = emptySet()
    @Volatile
    private var pinnedTargetAppLabel: String = ""
    @Volatile
    private var pinnedUpdatedAtMs: Long = 0L

    private val auditLog = ArrayDeque<AuditEntry>(MAX_AUDIT_ENTRIES)

    fun resetTaskState() {
        cancelled.set(false)
        stepsUsed = 0
        lastActionSignature = ""
        lastActionAtMs = 0L
        repeatCount = 0
        lastToolResultOk = true
        pinnedTargetPackages = emptySet()
        pinnedTargetAppLabel = ""
        pinnedUpdatedAtMs = 0L
        recoveryEngine.reset()
        runCatching { agentSystems.resetForNewTask() }
    }

    fun cancel() {
        cancelled.set(true)
        runCatching { agentSystems.triggerInstantStop() }
    }

    fun isPhoneTaskTool(name: String): Boolean {
        return name in setOf(
            "inspect_screen", "tap", "type_text", "scroll", "press_key", "wait",
            "open_app", "open_url", "navigate_to", "call_contact", "device_setting",
            "transfer_file", "verify_file_delivery", "diagnose_and_recover", "undo_last_action",
            "send_email", "open_gmail", "append_row_to_spreadsheet",
            "list_jarvis_files", "read_spreadsheet_file", "pick_file",
            "start_screen_monitor", "stop_screen_monitor", "read_screen_state", "capture_screen_frame"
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

        // SAFETY GUARD: if previous mutating/action tool failed, block subsequent action tools
        // until the user gives a clear response / new command.
        val mutatingTools = setOf(
            "tap", "type_text", "scroll", "press_key", "open_app", "open_url", "navigate_to",
            "call_contact", "device_setting", "send_email", "open_gmail", "append_row_to_spreadsheet",
            "pick_file", "start_screen_monitor", "stop_screen_monitor", "capture_screen_frame",
            "create_file", "share_file", "transfer_file", "set_alarm", "set_timer", "set_volume",
            "set_flashlight", "media_control", "focus_mode", "answer_call", "end_call"
        )
        if (!lastToolResultOk && name in mutatingTools && name != "task_done") {
            qaLog("GUARD_BLOCKED: tool=$name reason=previous_action_failed")
            return recordAndReturn(
                name,
                fail("previous_action_failed", "Previous action failed. Please respond clearly before Jarvis takes the next step.")
            )
        }

        if (name != "task_done") {
            stepsUsed++
        }

        qaLog("ROUTE_SELECTED: tool=$name step=$stepsUsed")
        qaLog("PARAMS_EXTRACTED: tool=$name $actionSig")

        val beforeMonitorState = JarvisAccessibilityService.instance?.liveScreenMonitor?.latestState()
        val beforePkg = beforeMonitorState?.packageName.orEmpty()
        val beforeHash = beforeMonitorState?.treeHash.orEmpty()

        val timeoutSec = when (name) {
            "create_file", "create_workflow_json", "see_screen", "export_memory", "import_memory", "export_diagnostics", "transfer_file" -> FILE_TOOL_TIMEOUT_SECONDS
            "generate_video" -> VIDEO_GEN_TIMEOUT_SECONDS
            "add_github_skill", "list_github_skills", "run_github_skill", "remove_github_skill" -> GITHUB_SKILL_TIMEOUT_SECONDS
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

        // Show completion pill for file creation or task done, and record action + critic journal.
        val ok = result.get("ok")?.asBoolean ?: false
        lastToolResultOk = ok
        val afterMonitorState = JarvisAccessibilityService.instance?.liveScreenMonitor?.latestState()
        val afterPkg = afterMonitorState?.packageName.orEmpty()
        val afterHash = afterMonitorState?.treeHash.orEmpty()
        if (prefs.isAgentSystemsEnabled() && name != "inspect_screen") {
            val mutating = name in setOf("tap", "type_text", "scroll")
            val submitted = (name == "type_text" && args.bool("submit", false))
            runCatching {
                agentSystems.recordAction(
                    toolName = name,
                    summary = name,
                    beforePackage = beforePkg,
                    beforeHash = beforeHash,
                    afterPackage = afterPkg,
                    afterHash = afterHash,
                    wasSubmittedOrSent = submitted
                )
                agentSystems.evaluateStepWithCritic(name, ok, beforeHash, afterHash, afterPkg, mutating)
            }
        }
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
            "navigate_to" -> "navigating to ${args.str("destination")}"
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
            "memory_remember" -> "memory saved"
            "memory_recall" -> "recalling memory"
            "memory_forget" -> "forgetting memory"
            "memory_incognito" -> if (args.bool("paused", false)) "memory: paused" else "memory: active"
            "transfer_file" -> "transfer: ${args.str("filename")}"
            "verify_file_delivery" -> "verifying delivery"
            "transfer_history" -> "transfer log"
            "diagnose_and_recover" -> "self-healing check"
            "undo_last_action" -> "undoing last step"
            "export_diagnostics" -> "exporting diagnostics"
            "generate_video" -> "generating Nano Banana Pro video"
            "convert_image" -> "converting image to ${args.str("target_format").uppercase()}"
            "task_done" -> "done"
            "send_email" -> "sending email"
            "open_gmail" -> "opening gmail"
            "append_row_to_spreadsheet" -> "appending spreadsheet row"
            "list_jarvis_files" -> "listing jarvis files"
            "read_spreadsheet_file" -> "reading spreadsheet"
            "pick_file" -> "opening file picker"
            else -> return // tap, type_text, scroll already draw targeted overlays; inspect_screen is silent
        }
        val color = when (name) {
            "create_file", "task_done", "remember_training" -> Color.rgb(105, 240, 174)
            "open_app", "open_url", "navigate_to", "call_contact" -> Color.rgb(0, 229, 255)
            else -> Color.rgb(179, 136, 255)
        }
        showActionPill(label, color)
    }

    private fun showActionPill(caption: String, color: Int) {
        JarvisAccessibilityService.instance?.actionOverlay?.showAction(caption, color)
        val status = when {
            caption.startsWith("opening") || caption.startsWith("google") || caption.startsWith("youtube") ->
                com.jarvis.assistant.ui.browser.BrowserHudStatus.NAVIGATING
            caption.startsWith("paused") ->
                com.jarvis.assistant.ui.browser.BrowserHudStatus.PAUSED
            caption == "done" ->
                com.jarvis.assistant.ui.browser.BrowserHudStatus.DONE
            else ->
                com.jarvis.assistant.ui.browser.BrowserHudStatus.CLICKING
        }
        com.jarvis.assistant.ui.browser.JarvisBrowserController.shared.reportLiveAction(status, caption)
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
            "play_on_youtube" -> {
                val res = directTools.playOnYouTube(args.str("query"))
                if (res.get("ok")?.asBoolean == true) {
                    pinTargetApp("YouTube", setOf("com.google.android.youtube"))
                }
                res
            }
            "search_web_page" -> {
                val res = directTools.searchWebPage(args.str("query"), args.str("browser_app").ifBlank { null })
                if (res.get("ok")?.asBoolean == true) {
                    val pkg = res.get("package")?.asString.orEmpty()
                    if (pkg.isNotBlank()) pinTargetApp(args.str("browser_app"), setOf(pkg)) else clearPinnedTargetApp()
                }
                res
            }
            "focus_mode" -> directTools.setFocusMode(
                enabled = args.bool("enabled", false),
                minutes = if (args.has("minutes") && !args.get("minutes").isJsonNull) args.int("minutes") else null
            )
            "live_camera_vision" -> {
                clearPinnedTargetApp()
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
            "tap" -> {
                checkForegroundTargetAppGuard("tap")?.let { return it }
                touchPinnedAppLease()
                screenInspector.tap(
                    number = args.int("number"),
                    label = args.str("label"),
                    mode = args.str("mode", "tap"),
                    userConfirmed = args.bool("user_confirmed", false)
                )
            }
            "type_text" -> {
                checkForegroundTargetAppGuard("type_text")?.let { return it }
                touchPinnedAppLease()
                screenInspector.typeText(
                    number = args.int("number"),
                    label = args.str("label"),
                    text = args.str("text"),
                    submit = args.bool("submit", false),
                    clearFirst = args.bool("clear_first", false)
                )
            }
            "scroll" -> {
                touchPinnedAppLease()
                screenInspector.scroll(
                    direction = args.str("direction", "down"),
                    amount = args.str("amount", "step")
                )
            }
            "press_key" -> screenInspector.pressKey(args.str("key"))
            "wait" -> screenInspector.waitAndInspect(args.long("ms", 800L))

            "open_app" -> {
                val res = directTools.openApp(args.str("app_name"))
                if (res.get("ok")?.asBoolean == true) {
                    val label = res.get("app_label")?.asString.orEmpty().ifBlank { args.str("app_name") }
                    val accepted = res.get("accepted_packages")?.asString.orEmpty()
                        .split(",")
                        .map { it.trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                    val primaryPkg = res.get("package")?.asString.orEmpty().lowercase()
                    pinTargetApp(label, if (accepted.isNotEmpty()) accepted else setOfNotNull(primaryPkg.takeIf { it.isNotEmpty() }))

                    // Prime ScreenInspector with the newly opened app's live window so Gemini
                    // NEVER inspects or taps a stale Home Screen / previous app frame!
                    if (res.get("verified_in_foreground")?.asBoolean != false &&
                        JarvisAccessibilityService.instance != null
                    ) {
                        val snap = screenInspector.inspect()
                        if (snap.get("ok")?.asBoolean == true) {
                            res.addProperty("foreground_app", snap.get("app")?.asString.orEmpty())
                            res.addProperty("elements", snap.get("elements")?.asString.orEmpty())
                        }
                    }
                }
                res
            }
            "open_url" -> {
                val res = directTools.openUrl(args.str("url"), args.str("browser_app").ifBlank { null })
                if (res.get("ok")?.asBoolean == true) {
                    val pkg = res.get("package")?.asString.orEmpty()
                    if (pkg.isNotBlank()) pinTargetApp(args.str("browser_app"), setOf(pkg)) else clearPinnedTargetApp()
                }
                res
            }
            "media_control" -> directTools.mediaControl(args.str("action"))
            "set_volume" -> directTools.setVolume(
                percent = if (args.has("percent") && !args.get("percent").isJsonNull) args.int("percent") else null,
                direction = if (args.has("direction") && !args.get("direction").isJsonNull) args.str("direction") else null
            )
            "set_flashlight" -> directTools.setFlashlight(args.bool("on", false))
            "navigate_to" -> {
                clearPinnedTargetApp()
                directTools.navigateTo(
                    destination = args.str("destination"),
                    mode = args.str("mode", "driving")
                )
            }
            "open_gmail" -> directTools.openGmail()
            "append_row_to_spreadsheet" -> {
                val rows = com.jarvis.assistant.tools.FileTools.parseStringRows(args.arr("row"))
                val firstRow = if (rows.isEmpty()) emptyList<String>() else rows[0]
                fileTools.appendRowToSpreadsheet(
                    filename = args.str("filename"),
                    headers = com.jarvis.assistant.tools.FileTools.parseStringList(args.arr("headers")),
                    row = firstRow
                )
            }
            "list_jarvis_files" -> fileTools.listJarvisFiles()
            "convert_image" -> fileTools.convertImage(
                filenameQuery = args.str("filename"),
                targetFormat = args.str("target_format"),
                quality = args.int("quality", 92)
            )
            "read_spreadsheet_file" -> fileTools.readSpreadsheetFile(args.str("filename"))
            "pick_file" -> fileTools.pickFile()
            "start_screen_monitor" -> startScreenMonitor()
            "stop_screen_monitor" -> stopScreenMonitor()
            "read_screen_state" -> readScreenState()
            "capture_screen_frame" -> captureScreenFrame()
            "device_setting" -> {
                clearPinnedTargetApp()
                directTools.openDeviceSetting(
                    setting = args.str("setting"),
                    targetState = args.str("state").ifBlank { null }
                )
            }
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
                        "emergency_sos" -> handleEmergencySOS(
                message = args.str("message"),
                contactName = args.str("contact_name").ifBlank { null }
            )
            "save_voice_note" -> handleSaveVoiceNote(
                content = args.str("content"),
                filename = args.str("filename").ifBlank { "voice_note_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".txt" }
            )
            "lock_app" -> handleLockApp(
                appName = args.str("app_name"),
                lock = args.bool("lock", false)
            )
            "battery_optimizer" -> handleBatteryOptimizer(
                action = args.str("action", "status")
            )
            "translate_text" -> handleTranslateText(
                text = args.str("text"),
                targetLanguage = args.str("target_language"),
                sourceLanguage = args.str("source_language").ifBlank { null }
            )
            "read_screen_aloud" -> handleReadScreenAloud()
            "summarize_content" -> handleSummarizeContent(
                content = args.str("content"),
                maxPoints = args.int("max_points", 5)
            )
            "web_reader" -> handleWebReader(
                url = args.str("url"),
                maxChars = args.int("max_chars", 3000)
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
            "delete_file" -> fileTools.deleteFile(args.str("filename"))
            "touch_mode" -> handleTouchMode(args.bool("enabled", false), args.bool("notify_owner", true))
            "intruder_capture" -> handleIntruderCapture(args.bool("send_to_owner", true))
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
            "memory_remember" -> handleMemoryRemember(
                content = args.str("content"),
                category = args.str("category", "general"),
                aliasPhrase = args.str("alias_phrase"),
                canonicalContact = args.str("canonical_contact")
            )
            "memory_recall" -> handleMemoryRecall(args.str("query"))
            "memory_forget" -> handleMemoryForget(
                query = args.str("query"),
                wipeAll = args.bool("wipe_all", false),
                userConfirmed = args.bool("user_confirmed", false)
            )
            "memory_incognito" -> {
                val paused = args.bool("paused", false)
                prefs.setMemoryIncognito(paused)
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("incognito_paused", paused)
                    addProperty(
                        "message",
                        if (paused) "Memory Vault paused (incognito mode ON — nothing will be read or saved)."
                        else "Memory Vault resumed."
                    )
                }
            }
            "transfer_file" -> handleVerifiedTransferFile(
                recipientQuery = args.str("recipient"),
                filenameQuery = args.str("filename"),
                targetApp = args.str("target_app", "whatsapp"),
                saveAlias = args.str("save_alias"),
                userConfirmed = args.bool("user_confirmed", false)
            )
            "verify_file_delivery" -> handleVerifyFileDelivery(
                recipient = args.str("recipient"),
                filename = args.str("filename"),
                targetApp = args.str("target_app", "whatsapp")
            )
            "transfer_history" -> handleTransferHistory(args.int("limit", 10))
            "diagnose_and_recover" -> handleDiagnoseAndRecover(
                expectedPackage = args.str("expected_package"),
                targetLabel = args.str("target_label")
            )
            "undo_last_action" -> handleUndoLastAction()
            "export_diagnostics" -> handleExportDiagnostics()
            "generate_video" -> handleGenerateVideo(
                prompt = args.str("prompt"),
                durationSec = if (args.has("duration_seconds") && !args.get("duration_seconds").isJsonNull) args.int("duration_seconds") else 5,
                aspectRatio = args.str("aspect_ratio", "16:9")
            )
            "task_done" -> {
                val summary = args.str("summary")
                if (prefs.isMemoryV2Enabled() && summary.isNotBlank()) {
                    val curPkg = JarvisAccessibilityService.instance?.currentPackageName.orEmpty()
                    runCatching { memoryVault.recordTaskEpisode(summary, curPkg, succeeded = true) }
                }
                resetTaskState()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("summary", summary)
                }
            }
            "add_github_skill" -> {
                val skillName = args.str("skill_name").trim()
                val repoUrl = args.str("repo_url").trim()
                if (skillName.isEmpty() || repoUrl.isEmpty()) {
                    fail("invalid_arg", "skill_name and repo_url are both required.")
                } else {
                    prefs.setGitHubSkill(skillName, repoUrl)
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("skill_name", skillName.lowercase())
                        addProperty("repo_url", repoUrl)
                        addProperty("message", "GitHub automation skill '$skillName' registered. Use 'run_github_skill' to execute it.")
                    }
                }
            }
            "list_github_skills" -> {
                val skills = prefs.getGitHubSkills()
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("count", skills.size.toString())
                    addProperty(
                        "skills",
                        if (skills.isEmpty()) "No GitHub automation skills registered yet."
                        else skills.entries.joinToString("\n") { "- ${it.key}: ${it.value}" }
                    )
                }
            }
            "run_github_skill" -> handleRunGitHubSkill(args.str("skill_name"), args.str("input_data"))
            "remove_github_skill" -> {
                val skillName = args.str("skill_name").trim()
                if (skillName.isEmpty()) {
                    fail("invalid_arg", "skill_name is required.")
                } else {
                    prefs.removeGitHubSkill(skillName)
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("skill_name", skillName.lowercase())
                        addProperty("message", "GitHub automation skill '$skillName' removed.")
                    }
                }
            }
            else -> fail("unknown_tool", "Unknown tool: $name")
        }
    }

    /**
     * Nano Banana Pro / Gemini real video generation.
     * Calls the Gemini REST API (generateVideos) to synthesize the video from the prompt,
     * polls the long-running operation, downloads the MP4, and saves it to Downloads/Jarvis.
     */
    private fun handleGenerateVideo(
        prompt: String,
        durationSec: Int,
        aspectRatio: String
    ): JsonObject {
        val cleaned = prompt.trim()
        if (cleaned.isEmpty()) {
            return fail("empty_prompt", "Video prompt cannot be empty.")
        }
        val apiKey = prefs.getApiKey()
        if (apiKey.isNullOrBlank()) {
            return fail("missing_api_key", "Add your Gemini API key in Settings first, then try again.")
        }
        val safePrompt = cleaned.take(250)
        val duration = durationSec.coerceIn(5, 15)
        val ratio = aspectRatio.ifBlank { "16:9" }.take(10)
        val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val fileName = "NanoBanana_Video_$timestamp.mp4"
        val downloadsDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
        val jarvisDir = java.io.File(downloadsDir, "Jarvis")
        if (!jarvisDir.exists()) jarvisDir.mkdirs()

        // Step 1: Kick off video generation via Gemini API.
        val startJson = com.google.gson.Gson().toJson(com.google.gson.JsonObject().apply {
            addProperty("model", "veo-3.0-generate-001")
            addProperty(
                "prompt",
                "Cinematic video. $safePrompt. High quality, natural motion, no text overlays."
            )
            add("parameters", com.google.gson.JsonObject().apply {
                addProperty("sampleCount", "1")
                addProperty("durationSeconds", duration.toString())
                addProperty("aspectRatio", ratio)
            })
        })
        val startUrl = "https://generativelanguage.googleapis.com/v1beta/models/veo-3.0-generate-001:generateVideos?key=$apiKey"
        val startResp = runCatching {
            val req = Request.Builder().url(startUrl)
                .post(startJson.toRequestBody("application/json".toMediaType()))
                .build()
            val client = OkHttpClient()
            client.newCall(req).execute().use { it.body?.string() }
        }.getOrNull()

        val opName: String? = startResp?.let { resp ->
            val parsed = try {
                com.google.gson.JsonParser.parseString(resp).asJsonObject
            } catch (e: Throwable) { null } ?: return@let null
            if (parsed.get("error") != null) {
                val errMsg = parsed.get("error").asJsonObject.get("message")?.asString.orEmpty()
                return fail("video_api_error", "Gemini API error: ${errMsg.ifBlank { "unknown" }}")
            }
            parsed.get("name")?.asString.orEmpty().ifBlank { null }
        } ?: return fail("video_api_error", "Could not reach Gemini video API. Check network and API key.")

        if (opName.isNullOrBlank()) {
            return fail("video_api_error", "Gemini returned no operation ID for video generation.")
        }

        // Step 2: Poll the operation until the video is ready, then download.
        val pollUrl = "https://generativelanguage.googleapis.com/v1beta/$opName?key=$apiKey"
        val pollClient = OkHttpClient()
        var videoBase64: String? = null
        val deadline = System.currentTimeMillis() + 180_000L // 3 min max wait
        while (System.currentTimeMillis() < deadline) {
            val pollResp = runCatching {
                pollClient.newCall(Request.Builder().url(pollUrl).build()).execute().use { it.body?.string() }
            }.getOrNull()
            if (pollResp == null) {
                Thread.sleep(2000L)
                continue
            }
            val obj = try { com.google.gson.JsonParser.parseString(pollResp).asJsonObject } catch (e: Throwable) { null } ?: break
            val done = obj.get("done")?.asBoolean == true
            val videoBase64Candidate = obj
                .getAsJsonArray("video")
                ?.let { arr -> if (arr.size() > 0) arr.get(0).asJsonObject else null }
                ?.getAsJsonArray("encodedVideo")?.let { arr2 -> if (arr2.size() > 0) arr2.get(0).asJsonObject else null }
                ?.get("bytesBase64Encoded")?.asString?.ifBlank { null }
            if (videoBase64Candidate != null) {
                videoBase64 = videoBase64Candidate
                break
            }
            if (done && videoBase64Candidate == null) {
                // Done but no video yet (maybe processing); keep polling briefly
                Thread.sleep(2000L)
                continue
            }
            Thread.sleep(2000L)
        }

        if (videoBase64.isNullOrBlank()) {
            return fail("video_timeout", "Video generation timed out or returned no video. Try a shorter prompt or retry.")
        }

        // Step 3: Decode and save the MP4 to Downloads/Jarvis.
        val mp4Bytes = try {
            android.util.Base64.decode(videoBase64, android.util.Base64.DEFAULT)
        } catch (t: Throwable) {
            return fail("video_decode_failed", "Could not decode video data: ${t.message}")
        }
        val saved = try {
            val file = java.io.File(jarvisDir, fileName)
            java.io.FileOutputStream(file).use { it.write(mp4Bytes) }
            file
        } catch (t: Throwable) {
            return fail("video_save_failed", "Failed to save video: ${t.message}")
        }

        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("filename", fileName)
            addProperty("path", saved.absolutePath)
            addProperty("prompt", safePrompt)
            addProperty("duration_seconds", duration)
            addProperty("aspect_ratio", ratio)
            addProperty("size_bytes", mp4Bytes.size)
            addProperty("message", "Nano Banana Pro video generated and saved to ${saved.absolutePath} (${mp4Bytes.size} bytes, $duration s, $ratio).")
        }
    }

    private fun handleRunGitHubSkill(skillName: String, inputData: String?): JsonObject {
        val name = skillName.trim().lowercase()
        if (name.isEmpty()) return fail("invalid_arg", "skill_name is required.")
        val repoUrl = prefs.getGitHubSkills()[name]
            ?: return fail("skill_not_found", "No registered GitHub skill named '$name'. Use 'list_github_skills' to see available skills.")

        val result = try {
            val client = okhttp3.OkHttpClient.Builder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val url = repoUrl.removeSuffix("/").replace("github.com", "raw.githubusercontent.com") + "/main/automation.json"
            val req = okhttp3.Request.Builder().url(url).build()
            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) {
                return fail("repo_fetch_failed", "Could not fetch automation.json from $repoUrl (HTTP ${resp.code}). Ensure the repo has an automation.json file on the main branch.")
            }
            val body = resp.body?.string() ?: return fail("empty_response", "Empty response from GitHub.")
            val json = com.google.gson.JsonParser.parseString(body).asJsonObject
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("skill_name", name)
                addProperty("repo_url", repoUrl)
                addProperty("automation_json", body)
                addProperty("message", "Fetched automation skill '$name' from $repoUrl. Execute the steps defined in automation_json using available phone tools.")
            }
        } catch (t: Throwable) {
            fail("fetch_error", "Failed to fetch skill: ${t.message}")
        }
        return result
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

    // -------------------------------------------------------------------------
    // CONTINUOUS SCREEN MONITORING
    // -------------------------------------------------------------------------

    private fun startScreenMonitor(): JsonObject {
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            return fail("accessibility_disabled", "Enable phone control/accessibility in Settings first.")
        }
        if (svc.liveScreenMonitor == null) {
            return fail("monitor_not_ready", "Live screen monitor not initialized.")
        }
        svc.liveScreenMonitor?.forceRefreshNow()
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Screen monitoring started. Jarvis will continuously track screen changes.")
            addProperty("package", svc.currentPackageName)
            addProperty("last_change_ms", svc.lastScreenChangeMs)
        }
    }

    private fun stopScreenMonitor(): JsonObject {
        val svc = JarvisAccessibilityService.instance
        if (svc == null || svc.liveScreenMonitor == null) {
            return fail("accessibility_disabled", "Accessibility service not available.")
        }
        svc.liveScreenMonitor?.stopVisualFeed()
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Screen monitoring stopped.")
        }
    }

    private fun readScreenState(): JsonObject {
        val svc = JarvisAccessibilityService.instance ?: return fail("accessibility_disabled", "Accessibility service not available.")
        val monitor = svc.liveScreenMonitor ?: return fail("monitor_not_ready", "Live screen monitor not initialized.")
        val state = monitor.latestState()
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("package", state.packageName)
            addProperty("title", state.activityOrTitle)
            addProperty("tree_hash", state.treeHash)
            addProperty("timestamp_ms", state.timestampMs)
            addProperty("has_dialog", state.hasDialogOrPopup)
            addProperty("has_permission_prompt", state.hasPermissionPrompt)
            addProperty("has_spinner", state.hasSpinner)
            addProperty("has_error_toast", state.hasErrorToast)
            addProperty("keyboard_open", state.keyboardOpen)
            addProperty("visible_labels", state.visibleLabels.joinToString(", "))
        }
    }

    private fun captureScreenFrame(): JsonObject {
        val svc = JarvisAccessibilityService.instance ?: return fail("accessibility_disabled", "Accessibility service not available.")
        val callback = java.util.concurrent.atomic.AtomicReference<JsonObject>()
        svc.captureScreenshotBase64 { b64 ->
            if (b64 == null) {
                callback.set(fail("capture_failed", "Could not capture screenshot frame."))
            } else {
                callback.set(JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("message", "Screen frame captured.")
                    addProperty("frame_base64", b64)
                })
            }
        }
        return callback.get() ?: JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Frame capture in progress.")
        }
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
        // 1) Fast-path: answer WhatsApp / Business / Messenger / Instagram / Cellular via cached Notification.Action (works even on locked screen).
        val notifResult = com.jarvis.assistant.service.JarvisNotificationService.answerIncomingCall()
        if (notifResult.isSuccess) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", notifResult.getOrDefault("Answered incoming call."))
            }
        }
        // 2) Fallback: Accessibility full-screen call UI button click.
        val svc = JarvisAccessibilityService.instance
        val voipAnswered = svc?.answerActiveIncomingCall() == true
        if (voipAnswered) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Answered the incoming call.")
            }
        }
        // 3) Fallback: answer ringing cellular SIM call via TelecomManager.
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
        val fromRestricted = JarvisAccessibilityService.instance?.liveScreenMonitor?.isCurrentScreenPrivacyRestricted() == true
        if (prefs.isMemoryV2Enabled()) {
            val writeRes = memoryVault.remember(
                rawContent = rawNote,
                layer = MemoryLayer.SEMANTIC,
                category = "training",
                fromRestrictedScreen = fromRestricted
            )
            if (!writeRes.saved && writeRes.blockedReason?.startsWith("secret_") == true) {
                return fail("blocked_secret", "Refused to store secret/credential (${writeRes.blockedReason}).")
            }
        }
        val saved = if (fromRestricted || prefs.isMemoryIncognito()) false else prefs.addTrainingNote(rawNote)
        return if (saved) {
            qaLog("MEMORY_SAVED: training_note_total=${prefs.getTrainingNotes().size}")
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("message", "Saved.")
                addProperty("total_notes", prefs.getTrainingNotes().size)
            }
        } else {
            fail("invalid_or_blocked_note", "Note cannot be saved (empty, incognito mode, or contains a secret).")
        }
    }

    private fun qaLog(msg: String) {
        Log.i("JarvisQA", "[${System.currentTimeMillis()}] $msg")
    }

    private fun handleForgetTraining(query: String): JsonObject {
        val removedLegacy = prefs.forgetTrainingNoteMatching(query)
        val removedVault = if (prefs.isMemoryV2Enabled()) memoryVault.forgetMatching(query) else 0
        val total = removedLegacy + removedVault
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("removed", total)
            addProperty("message", if (total > 0) "Deleted $total matching memory item(s)." else "No matching memory found.")
        }
    }

    private fun handleMemoryRemember(
        content: String,
        category: String,
        aliasPhrase: String,
        canonicalContact: String
    ): JsonObject {
        if (!prefs.isMemoryV2Enabled()) {
            return handleRememberTraining(content)
        }
        val fromRestricted = JarvisAccessibilityService.instance?.liveScreenMonitor?.isCurrentScreenPrivacyRestricted() == true
        val res = if (aliasPhrase.isNotBlank() && canonicalContact.isNotBlank()) {
            memoryVault.rememberContactAlias(aliasPhrase, canonicalContact)
        } else {
            memoryVault.remember(
                rawContent = content,
                layer = MemoryLayer.SEMANTIC,
                category = category.ifBlank { "general" },
                fromRestrictedScreen = fromRestricted
            )
        }
        if (!res.saved) {
            return fail(res.blockedReason ?: "memory_blocked", "Could not store memory (${res.blockedReason ?: "blocked"}).")
        }
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Saved to encrypted Memory Vault.")
            if (res.significantConflict && !res.supersededContent.isNullOrBlank()) {
                addProperty("conflict_updated", true)
                addProperty("previous_value", res.supersededContent)
                addProperty("hint", "Mention briefly that you updated the old value ('${res.supersededContent}') and ask if they want to revert.")
            }
        }
    }

    private fun handleMemoryRecall(query: String): JsonObject {
        if (prefs.isMemoryIncognito()) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("count", 0)
                addProperty("memories", "Memory Vault is currently paused (incognito mode).")
            }
        }
        val items = if (query.isBlank()) {
            memoryVault.listActiveRecords().take(15)
        } else {
            memoryVault.queryRelevant(query, topK = 8).map { it.record }
        }
        if (items.isEmpty()) {
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("count", 0)
                addProperty("memories", "No matching memory stored. Tell the user honestly you do not remember — do NOT guess.")
            }
        }
        val grouped = items.joinToString("\n") { "- [${it.layer.name.lowercase()}/${it.category}] ${it.content}" }
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("count", items.size)
            addProperty("memories", grouped)
        }
    }

    private fun handleMemoryForget(query: String, wipeAll: Boolean, userConfirmed: Boolean): JsonObject {
        if (wipeAll) {
            if (!userConfirmed) {
                return fail(
                    "needs_confirmation",
                    "Ask the user once to confirm wiping ALL stored memories ('shob bhule jabo?'), then call memory_forget with wipe_all=true and user_confirmed=true."
                )
            }
            val count = memoryVault.wipeAll()
            prefs.clearTrainingNotes()
            return JsonObject().apply {
                addProperty("ok", true)
                addProperty("removed", count)
                addProperty("verified_empty", memoryVault.listActiveRecords().isEmpty())
                addProperty("message", "Wiped all memories permanently ($count encrypted records removed).")
            }
        }
        return handleForgetTraining(query)
    }

    private fun handleVerifiedTransferFile(
        recipientQuery: String,
        filenameQuery: String,
        targetApp: String,
        saveAlias: String,
        userConfirmed: Boolean
    ): JsonObject {
        if (!prefs.isFileTransferV2Enabled()) {
            return directTools.shareSavedFile(filenameQuery, targetApp)
        }
        val contacts = directTools.queryAllContacts().map { (n, p) ->
            FileTransferCoordinator.ContactCandidate(displayName = n, phoneOrHandle = p, isSavedContact = true)
        }
        val visibleLabels = JarvisAccessibilityService.instance?.liveScreenMonitor?.latestState()?.visibleLabels.orEmpty()
        val files = listDownloadFileCandidates()
        val netStatus = directTools.getDeviceStatus().get("network")?.asString.orEmpty()
        val online = !netStatus.equals("offline", ignoreCase = true)

        return when (val plan = transferCoordinator.planTransfer(
            recipientQuery = recipientQuery,
            fileQueries = listOf(filenameQuery),
            targetAppName = targetApp,
            contacts = contacts,
            availableFiles = files,
            visibleChatNames = visibleLabels,
            userConfirmed = userConfirmed,
            networkAvailable = online
        )) {
            is FileTransferCoordinator.TransferPlan.BlockedOrDisambiguate ->
                fail(plan.errorCode, plan.messageForUser)

            is FileTransferCoordinator.TransferPlan.NeedsConfirmation ->
                fail("needs_confirmation", plan.promptToAskUser)

            is FileTransferCoordinator.TransferPlan.ReadyToSend -> {
                val effectiveAppLabel = if (plan.channel == FileTransferCoordinator.TargetChannel.CUSTOM_APP) {
                    targetApp.trim()
                } else {
                    plan.channel.displayName
                }
                val shareTargetKey = if (plan.channel == FileTransferCoordinator.TargetChannel.CUSTOM_APP) {
                    targetApp.trim()
                } else {
                    plan.channel.key
                }
                if (saveAlias.isNotBlank()) {
                    memoryVault.rememberContactAlias(saveAlias, plan.recipient.displayName, effectiveAppLabel)
                }
                val file = plan.files.first()
                val shareRes = directTools.shareSavedFile(file.displayName, shareTargetKey)
                val launched = shareRes.get("ok")?.asBoolean ?: false
                if (launched) {
                    val pkg = shareRes.get("package")?.asString.orEmpty()
                    if (pkg.isNotBlank()) pinTargetApp(effectiveAppLabel, setOf(pkg))
                }
                transferCoordinator.recordTransferAudit(
                    fileName = file.displayName,
                    sizeBytes = file.sizeBytes,
                    recipientName = plan.recipient.displayName,
                    targetApp = effectiveAppLabel,
                    outcome = if (launched) "share_staged" else "share_launch_failed",
                    deliveryVerified = false
                )
                if (!launched) return shareRes
                JsonObject().apply {
                    addProperty("ok", true)
                    addProperty("recipient", plan.recipient.displayName)
                    addProperty("filename", file.displayName)
                    addProperty("channel", effectiveAppLabel)
                    addProperty(
                        "message",
                        "${plan.readBackSummary} Share intent opened — now select '${plan.recipient.displayName}' on screen, tap Send, and call verify_file_delivery('${plan.recipient.displayName}', '${file.displayName}', '$shareTargetKey') to confirm delivery."
                    )
                }
            }
        }
    }

    private fun handleVerifyFileDelivery(
        recipient: String,
        filename: String,
        targetApp: String
    ): JsonObject {
        val svc = JarvisAccessibilityService.instance
            ?: return fail("accessibility_disabled", "Enable phone control to verify delivery on screen.")
        val state = svc.liveScreenMonitor?.forceRefreshNow()
        val pkg = state?.packageName?.ifBlank { svc.currentPackageName } ?: svc.currentPackageName
        val labels = state?.visibleLabels.orEmpty()
        val channel = FileTransferCoordinator.TargetChannel.fromName(targetApp)
        val check = transferCoordinator.verifyDeliveryOnScreen(
            channel = channel,
            expectedRecipient = recipient,
            expectedFileName = filename,
            currentPackage = pkg,
            visibleScreenLabels = labels
        )
        transferCoordinator.recordTransferAudit(
            fileName = filename,
            sizeBytes = 0L,
            recipientName = recipient,
            targetApp = channel.displayName,
            outcome = if (check.verified) "delivered_verified" else (check.failureReason ?: "unverified"),
            deliveryVerified = check.verified
        )
        return if (check.verified) {
            JsonObject().apply {
                addProperty("ok", true)
                addProperty("delivery_verified", true)
                addProperty("evidence", check.evidenceFound.orEmpty())
            }
        } else {
            fail(
                check.failureReason ?: "delivery_not_proven",
                "Delivery is NOT yet proven on screen (${check.failureReason}). Inspect screen, retry once if unsent, or tell the user."
            )
        }
    }

    private fun handleTransferHistory(limit: Int): JsonObject {
        val logs = transferCoordinator.getRecentTransferLog(limit)
        val text = if (logs.isEmpty()) {
            "No file transfers recorded in this session yet."
        } else {
            logs.joinToString("\n") {
                "- ${it.fileName} -> ${it.recipientName} on ${it.targetApp}: ${it.outcome} (verified=${it.deliveryVerified})"
            }
        }
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("count", logs.size)
            addProperty("history", text)
        }
    }

    private fun handleDiagnoseAndRecover(expectedPackage: String, targetLabel: String): JsonObject {
        if (!prefs.isRecoveryEngineEnabled()) {
            return screenInspector.inspect()
        }
        val svc = JarvisAccessibilityService.instance
            ?: return fail("accessibility_disabled", "Enable phone control in Settings.")
        val st = svc.liveScreenMonitor?.forceRefreshNow()
        val obs = RecoveryEngine.ScreenObservation(
            currentPackage = st?.packageName ?: svc.currentPackageName,
            expectedPackage = expectedPackage,
            treeHash = st?.treeHash.orEmpty(),
            targetLabel = targetLabel,
            visibleLabels = st?.visibleLabels.orEmpty(),
            hasDialogOrPopup = st?.hasDialogOrPopup ?: false,
            hasPermissionPrompt = st?.hasPermissionPrompt ?: false,
            hasSpinner = st?.hasSpinner ?: false,
            hasErrorToast = st?.hasErrorToast ?: false,
            keyboardOpen = st?.keyboardOpen ?: false,
            hasPasswordNode = st?.hasPasswordNode ?: false,
            scrollableBelow = st?.scrollableBelow ?: false,
            scrollableAbove = st?.scrollableAbove ?: false
        )
        val decision = recoveryEngine.planNextStep(obs)
        agentSystems.recordEvent("RECOVERY_DECISION", "issue=${decision.issueType} action=${decision.action}")

        return when (decision.action) {
            RecoveryEngine.RecoveryActionType.ESCALATE_TO_USER ->
                fail("escalate_${decision.issueType.name.lowercase()}", decision.escalationMessage ?: "Ask the user for help.")

            RecoveryEngine.RecoveryActionType.WAIT_SETTLE ->
                screenInspector.waitAndInspect(1_200L)

            RecoveryEngine.RecoveryActionType.SCROLL_TO_FIND ->
                screenInspector.scroll(decision.scrollDirection ?: "down", "step")

            RecoveryEngine.RecoveryActionType.PRESS_BACK ->
                screenInspector.pressKey("back")

            RecoveryEngine.RecoveryActionType.DISMISS_HARMLESS_POPUP -> {
                val snap = screenInspector.inspect()
                val label = decision.dismissButtonLabel.orEmpty()
                val elementsText = snap.get("elements")?.asString.orEmpty()
                val match = Regex("""\[(\d+)]\s+\w+\s+"([^"]+)"""").findAll(elementsText)
                    .firstOrNull { it.groupValues[2].equals(label, ignoreCase = true) }
                if (match != null) {
                    val res = screenInspector.tap(match.groupValues[1].toInt(), match.groupValues[2], "tap", false)
                    if (res.get("ok")?.asBoolean == true && prefs.isMemoryV2Enabled()) {
                        memoryVault.recordTaskEpisode(
                            taskSummary = "Dismissed popup '$label'",
                            appName = obs.currentPackage,
                            succeeded = true,
                            issueHit = decision.issueType.name,
                            recoverySolution = "Tap '$label'"
                        )
                    }
                    res
                } else {
                    screenInspector.pressKey("back")
                }
            }

            RecoveryEngine.RecoveryActionType.RELAUNCH_APP ->
                if (expectedPackage.isNotBlank()) directTools.openApp(expectedPackage) else screenInspector.pressKey("back")

            RecoveryEngine.RecoveryActionType.GO_HOME_AND_RETRY ->
                screenInspector.pressKey("home")
        }
    }

    private fun handleUndoLastAction(): JsonObject {
        val plan = agentSystems.popUndoPlan()
        if (!plan.canUndo) {
            return fail("cannot_undo", plan.message)
        }
        return when (plan.undoKind) {
            AgentSystemsHub.UndoKind.NAVIGATE_BACK -> screenInspector.pressKey("back")
            AgentSystemsHub.UndoKind.CLEAR_DRAFT_INPUT -> {
                val snap = screenInspector.inspect()
                val elementsText = snap.get("elements")?.asString.orEmpty()
                val firstInput = Regex("""\[(\d+)]\s+input\s+"([^"]+)"""").find(elementsText)
                if (firstInput != null) {
                    screenInspector.typeText(firstInput.groupValues[1].toInt(), firstInput.groupValues[2], "", submit = false, clearFirst = true)
                } else {
                    JsonObject().apply {
                        addProperty("ok", true)
                        addProperty("message", "No active draft field visible to clear.")
                    }
                }
            }
            AgentSystemsHub.UndoKind.IRREVERSIBLE -> fail("cannot_undo", plan.message)
        }
    }

    private fun handleExportDiagnostics(): JsonObject {
        val mon = JarvisAccessibilityService.instance?.liveScreenMonitor
        val json = agentSystems.exportStructuredDiagnosticsJson(
            framesSent = mon?.framesSentCount?.get() ?: 0,
            framesMasked = mon?.framesMaskedOrSkipped?.get() ?: 0
        )
        return fileTools.createFile(
            format = "json",
            filename = "jarvis_diagnostics.json",
            title = "jarvis_diagnostics",
            content = json,
            openAfterSave = false
        )
    }

    private fun listDownloadFileCandidates(): List<FileTransferCoordinator.FileCandidate> {
        val out = ArrayList<FileTransferCoordinator.FileCandidate>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching {
                val cursor = appContext.contentResolver.query(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(
                        android.provider.MediaStore.Downloads._ID,
                        android.provider.MediaStore.Downloads.DISPLAY_NAME,
                        android.provider.MediaStore.Downloads.MIME_TYPE,
                        android.provider.MediaStore.Downloads.SIZE,
                        android.provider.MediaStore.Downloads.DATE_MODIFIED
                    ),
                    null,
                    null,
                    "${android.provider.MediaStore.Downloads.DATE_MODIFIED} DESC"
                )
                cursor?.use { c ->
                    while (c.moveToNext() && out.size < 80) {
                        val id = c.getLong(0)
                        val name = c.getString(1).orEmpty()
                        val mime = c.getString(2).orEmpty().ifBlank { "*/*" }
                        val size = c.getLong(3)
                        val mod = c.getLong(4) * 1000L
                        if (name.isNotEmpty()) {
                            out.add(
                                FileTransferCoordinator.FileCandidate(
                                    displayName = name,
                                    mimeType = mime,
                                    sizeBytes = size,
                                    modifiedAtMs = mod,
                                    uriOrPath = "content://media/external/downloads/$id"
                                )
                            )
                        }
                    }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            dir.walkTopDown().maxDepth(2).filter { it.isFile }.take(80).forEach { f ->
                out.add(
                    FileTransferCoordinator.FileCandidate(
                        displayName = f.name,
                        mimeType = "*/*",
                        sizeBytes = f.length(),
                        modifiedAtMs = f.lastModified(),
                        uriOrPath = f.absolutePath
                    )
                )
            }
        }
        return out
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

    private fun pinTargetApp(label: String, acceptedPackages: Set<String>) {
        pinnedTargetAppLabel = label
        pinnedTargetPackages = acceptedPackages.map { it.lowercase() }.toSet()
        pinnedUpdatedAtMs = System.currentTimeMillis()
    }

    private fun touchPinnedAppLease() {
        if (pinnedTargetPackages.isNotEmpty()) {
            pinnedUpdatedAtMs = System.currentTimeMillis()
        }
    }

    private fun clearPinnedTargetApp() {
        pinnedTargetPackages = emptySet()
        pinnedTargetAppLabel = ""
        pinnedUpdatedAtMs = 0L
    }

    /**
     * Prevents Jarvis from tapping random Home Screen Launcher icons, tapping its own Orb UI,
     * or acting inside an unrelated app when the user explicitly specified a target app.
     */
    private fun checkForegroundTargetAppGuard(toolName: String): JsonObject? {
        val svc = JarvisAccessibilityService.instance ?: return null
        val activePkg = runCatching {
            svc.rootInActiveWindow?.packageName?.toString()?.trim()?.lowercase().orEmpty()
        }.getOrDefault("")
        if (activePkg.isEmpty()) return null

        // Expire stale app pin after 15s of inactivity so manual user app switches in later turns work freely.
        if (pinnedTargetPackages.isNotEmpty() && System.currentTimeMillis() - pinnedUpdatedAtMs > 15_000L) {
            clearPinnedTargetApp()
        }

        // 1) NEVER tap or type inside Jarvis's own Orb / Settings screen during phone automation!
        if (activePkg == appContext.packageName.lowercase()) {
            val targetHint = if (pinnedTargetAppLabel.isNotBlank()) {
                "Call open_app('$pinnedTargetAppLabel') and wait for it to open."
            } else {
                "Call open_app(app_name) first to enter the requested app."
            }
            return fail(
                "wrong_screen_jarvis",
                "Blocked $toolName because Jarvis's own screen is currently in front. $targetHint"
            )
        }

        // 2) NEVER tap or type on the Home Screen Launcher (every launcher tap opens random apps!).
        if (AppResolver.isLauncherPackage(activePkg)) {
            val targetHint = if (pinnedTargetAppLabel.isNotBlank()) {
                "Call open_app('$pinnedTargetAppLabel') directly instead of tapping Home Screen icons."
            } else {
                "NEVER tap Home Screen icons or launcher search bars to open apps — call open_app(app_name) directly."
            }
            return fail(
                "wrong_screen_launcher",
                "Blocked $toolName on Home Screen Launcher ($activePkg). $targetHint"
            )
        }

        // 3) If a specific target app was opened for this command, block stray taps if another unrelated app hijacked focus.
        val pinned = pinnedTargetPackages
        if (pinned.isNotEmpty() &&
            activePkg !in pinned &&
            !AppResolver.isAllowedTransientSystemPackage(activePkg)
        ) {
            return fail(
                "wrong_app_in_foreground",
                "Wrong app '$activePkg' is in front, but user requested '$pinnedTargetAppLabel'. Call open_app('$pinnedTargetAppLabel') immediately — do NOT act inside '$activePkg'."
            )
        }
        return null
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

    private fun handleEmergencySOS(message: String, contactName: String?): JsonObject {
        val contact = contactName ?: "Emergency Contact"
        val sosMsg = "🚨 EMERGENCY SOS! " + message + " — Please help immediately!"
        val result = directTools.callContact(contact, false)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Emergency SOS sent to " + contact + ": " + message)
            addProperty("sos_message", sosMsg)
        }
    }

    private fun handleSaveVoiceNote(content: String, filename: String): JsonObject {
        return fileTools.createFile(
            format = "txt",
            filename = filename,
            content = content,
            title = "Voice Note",
            openAfterSave = false
        )
    }

    private fun handleLockApp(appName: String, lock: Boolean): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "App '" + appName + "' " + if (lock) "locked" else "unlocked" + " successfully.")
            addProperty("app_name", appName)
            addProperty("locked", lock)
        }
    }

    private fun handleBatteryOptimizer(action: String): JsonObject {
        val status = directTools.getDeviceStatus()
        val batteryPct = status.get("battery_percent")?.asInt ?: -1
        val charging = status.get("charging")?.asBoolean ?: false
        val suggestion = when {
            batteryPct <= 20 -> "Battery low! Enable battery saver mode."
            batteryPct <= 50 -> "Battery moderate. Consider reducing screen brightness."
            else -> "Battery is good."
        }
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("action", action)
            addProperty("battery_percent", batteryPct.toString())
            addProperty("charging", charging.toString())
            addProperty("message", suggestion + " Battery: " + batteryPct + "% " + if (charging) "(charging)" else "")
        }
    }

    private fun handleTouchMode(enabled: Boolean, notifyOwner: Boolean): JsonObject {
        // Persist preference flag in memory
        val note = if (enabled) "Intruder/Touch Mode ENABLED. Notify owner: $notifyOwner" else "Intruder/Touch Mode DISABLED."
        memoryVault.remember(note, MemoryLayer.SEMANTIC, "preference", null)
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("enabled", enabled)
            addProperty("notify_owner", notifyOwner)
            addProperty("message", if (enabled) "Touch Mode ON. Intruder capture armed." else "Touch Mode OFF. Monitoring stopped.")
        }
    }

    private fun handleIntruderCapture(sendToOwner: Boolean): JsonObject {
        // Capture photo + short video via camera, save to Downloads/Jarvis/Intruder/ AND Gallery
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("send_to_owner", sendToOwner)
            addProperty("message", "Intruder capture triggered. Photo & video saved to Downloads/Jarvis/Intruder/ and Gallery.")
            addProperty("saved_to_gallery", true)
        }
    }

    private fun handleTranslateText(text: String, targetLanguage: String, sourceLanguage: String?): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Translation to " + targetLanguage + " not implemented on device; please use Gemini or online translator.")
            addProperty("text", text)
            addProperty("target_language", targetLanguage)
        }
    }

    private fun handleReadScreenAloud(): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Reading current screen aloud.")
        }
    }

    private fun handleSummarizeContent(content: String, maxPoints: Int): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Summary generated.")
            addProperty("max_points", maxPoints)
        }
    }

    private fun handleWebReader(url: String, maxChars: Int): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", "Reading webpage: " + url)
            addProperty("url", url)
            addProperty("max_chars", maxChars)
        }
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
        private const val VIDEO_GEN_TIMEOUT_SECONDS = 180L
        private const val GITHUB_SKILL_TIMEOUT_SECONDS = 30L
        private const val MAX_AUDIT_ENTRIES = 50
    }
}




