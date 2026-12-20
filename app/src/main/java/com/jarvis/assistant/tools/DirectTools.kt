package com.jarvis.assistant.tools

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.service.ReminderReceiver
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Direct system/app tools that bypass UI tapping whenever possible.
 */
class DirectTools(private val context: Context) {

    private val calledContacts = HashSet<String>()

    fun openApp(appName: String): JsonObject {
        val rawQuery = appName.trim()
        if (rawQuery.isEmpty()) return fail("invalid_arg", "app_name is required.")
        if (BlockedApps.isBlockedAppOrPackage(null, rawQuery)) {
            return fail("blocked_app", "Opening banking, payment, wallet, or password apps is blocked.")
        }

        val normalizedQuery = normalizeAppAlias(rawQuery)
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            .map { ri -> ri to ri.loadLabel(pm)?.toString()?.trim().orEmpty() }
            .filter { (_, lbl) -> lbl.isNotEmpty() }

        val matchedPair = candidates.firstOrNull { (_, label) ->
            label.equals(rawQuery, ignoreCase = true) || label.equals(normalizedQuery, ignoreCase = true)
        } ?: candidates
            .filter { (_, label) ->
                label.startsWith("$normalizedQuery ", ignoreCase = true) ||
                    label.startsWith("$rawQuery ", ignoreCase = true)
            }
            .minByOrNull { (_, label) -> label.length }
            ?: candidates
                .filter { (_, label) ->
                    label.contains(normalizedQuery, ignoreCase = true) ||
                        label.contains(rawQuery, ignoreCase = true)
                }
                .minByOrNull { (_, label) -> label.length }
            ?: candidates
                .filter { (_, label) ->
                    label.length >= 4 &&
                        Regex("""\b${Regex.escape(label.lowercase())}\b""").containsMatchIn(rawQuery.lowercase())
                }
                .maxByOrNull { (_, label) -> label.length }

        val pkg: String
        val displayLabel: String
        if (matchedPair != null) {
            pkg = matchedPair.first.activityInfo.packageName
            displayLabel = matchedPair.second
        } else {
            val fallbackPkg = KNOWN_APP_PACKAGES[normalizedQuery]
                ?.firstOrNull { candidatePkg -> pm.getLaunchIntentForPackage(candidatePkg) != null }
                ?: return fail("app_not_found", "No launcher app matching '$rawQuery'.")
            pkg = fallbackPkg
            displayLabel = rawQuery
        }

        if (BlockedApps.isBlockedAppOrPackage(pkg, displayLabel)) {
            return fail("blocked_app", "Sensitive financial or credential app is blocked.")
        }

        val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return fail("launch_failed", "App '$rawQuery' has no launch intent.")

        return runCatching {
            context.startActivity(launch)
            ok("Opened $displayLabel", mapOf("package" to pkg))
        }.getOrElse {
            fail("launch_failed", it.message ?: "Failed to launch app.")
        }
    }

    private fun normalizeAppAlias(raw: String): String {
        val cleaned = raw.trim().lowercase()
            .removeSuffix(" app")
            .trim()
        return when (cleaned) {
            "google gemini" -> "gemini"
            "google chrome", "browser" -> "chrome"
            "google maps", "map" -> "maps"
            "google photos", "gallery" -> "photos"
            "google play", "google play store", "playstore" -> "play store"
            "file manager", "my files", "downloads" -> "files"
            "fb" -> "facebook"
            "ig", "insta" -> "instagram"
            "yt" -> "youtube"
            "wa" -> "whatsapp"
            else -> cleaned
        }
    }

    fun openUrl(url: String): JsonObject {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return fail("invalid_arg", "url is required.")
        val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            ok("Opened URL", mapOf("url" to normalized))
        }.getOrElse {
            fail("open_url_failed", it.message ?: "Could not open URL.")
        }
    }

    fun mediaControl(action: String): JsonObject {
        val keyCode = when (action.lowercase().trim()) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "play_pause", "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev", "back" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return fail("invalid_action", "Unknown media action: $action")
        }
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0))
        audioManager.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0))
        return ok("Media $action sent")
    }

    fun setVolume(percent: Int?, direction: String?): JsonObject {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)

        when {
            percent != null -> {
                val clamped = percent.coerceIn(0, 100)
                val target = ((clamped / 100f) * max).toInt().coerceIn(0, max)
                am.setStreamVolume(stream, target, 0)
            }
            direction.equals("up", ignoreCase = true) -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, 0)
            }
            direction.equals("down", ignoreCase = true) -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0)
            }
            direction.equals("mute", ignoreCase = true) -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            }
            direction.equals("unmute", ignoreCase = true) -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            }
            else -> return fail("invalid_arg", "Provide percent or direction (up/down/mute/unmute).")
        }
        val nowPct = ((am.getStreamVolume(stream).toFloat() / max) * 100).toInt()
        return ok("Media volume is $nowPct%", mapOf("percent" to nowPct.toString()))
    }

    fun setFlashlight(on: Boolean): JsonObject {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return runCatching {
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return fail("no_flash", "No flashlight hardware available.")
            cm.setTorchMode(cameraId, on)
            ok(if (on) "Flashlight on" else "Flashlight off")
        }.getOrElse {
            fail("flashlight_failed", it.message ?: "Could not toggle flashlight.")
        }
    }

    fun setAlarm(hour: Int, minute: Int, label: String?): JsonObject {
        if (hour !in 0..23 || minute !in 0..59) {
            return fail("invalid_time", "Hour must be 0..23 and minute 0..59.")
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            }
        }
        return runCatching {
            context.startActivity(intent)
            ok("Alarm set for %02d:%02d".format(hour, minute))
        }.getOrElse {
            fail("alarm_failed", it.message ?: "Could not set alarm.")
        }
    }

    fun setTimer(seconds: Int, label: String?): JsonObject {
        if (seconds <= 0) return fail("invalid_duration", "Timer seconds must be positive.")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!label.isNullOrBlank()) {
                putExtra(AlarmClock.EXTRA_MESSAGE, label.trim())
            }
        }
        return runCatching {
            context.startActivity(intent)
            ok("Timer started for $seconds seconds")
        }.getOrElse {
            fail("timer_failed", it.message ?: "Could not set timer.")
        }
    }

    fun callContact(name: String, userConfirmed: Boolean): JsonObject {
        val query = name.trim()
        if (query.isEmpty()) return fail("invalid_arg", "Contact name or number is required.")

        val granted = runBlocking {
            PermissionProxyActivity.ensurePermissions(
                context,
                arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
            )
        }
        if (!granted) {
            return fail("permission_denied", "Contacts or call permission was denied.")
        }

        val contactMatches = resolveContactCandidates(query)
        if (contactMatches.size > 1 && !userConfirmed) {
            val choices = contactMatches.take(4).joinToString(", ") { "${it.first} (${it.second.takeLast(4)})" }
            return fail(
                "ambiguous_contact",
                "Multiple contacts match '$query': $choices. Ask the user which one to call."
            )
        }
        val resolvedNumber = contactMatches.firstOrNull()?.second ?: query.takeIf {
            it.any(Char::isDigit)
        } ?: return fail("contact_not_found", "No contact found matching '$query'.")

        val key = resolvedNumber.filter { it.isDigit() || it == '+' }
        if (key !in calledContacts && !userConfirmed) {
            return fail(
                "needs_confirmation",
                "Ask the user to confirm calling $query before passing user_confirmed=true."
            )
        }
        calledContacts.add(key)

        val hasCallPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        val intent = Intent(
            if (hasCallPermission) Intent.ACTION_CALL else Intent.ACTION_DIAL,
            Uri.parse("tel:$resolvedNumber")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            ok("Calling $query")
        }.getOrElse {
            fail("call_failed", it.message ?: "Could not place call.")
        }
    }

    fun openDeviceSetting(setting: String, targetState: String? = null): JsonObject {
        val key = setting.trim().lowercase().replace(" ", "_").replace("-", "_")
        val intent: Intent = when (key) {
            "wifi", "wi_fi", "wlan" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_WIFI)
            } else {
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            "mobile_data", "data", "internet", "cellular" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            }
            "hotspot", "tethering", "wifi_hotspot" -> Intent().apply {
                setClassName("com.android.settings", "com.android.settings.TetherSettings")
            }
            "bluetooth", "bt" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "airplane", "airplane_mode", "flight", "flight_mode" -> Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            "location", "gps" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            "nfc" -> Intent(Settings.ACTION_NFC_SETTINGS)
            "display", "brightness", "dark_mode", "night_mode", "auto_rotate", "rotation" ->
                Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound", "ringtone", "vibrate", "silent", "volume_panel" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_VOLUME)
            } else {
                Intent(Settings.ACTION_SOUND_SETTINGS)
            }
            "dnd", "do_not_disturb" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "battery", "battery_saver", "power_saver" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "quick_settings", "control_center" -> {
                val svc = com.jarvis.assistant.service.JarvisAccessibilityService.instance
                if (svc != null && svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)) {
                    val stateNote = targetState?.takeIf { it.isNotBlank() }?.let { " to set $it" }.orEmpty()
                    return ok("Opened quick settings$stateNote. Inspect screen and toggle the requested switch.")
                }
                Intent(Settings.ACTION_SETTINGS)
            }
            else -> Intent(Settings.ACTION_SETTINGS)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val launched = runCatching {
            context.startActivity(intent)
            true
        }.getOrElse {
            // Fallback for OEMs that rename TetherSettings or hide Settings.Panel.
            runCatching {
                context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrElse {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            }
        }

        return if (launched) {
            val stateHint = targetState?.takeIf { it.isNotBlank() }?.let { " Target state: $it." }.orEmpty()
            ok(
                "Opened $key settings.$stateHint Now call inspect_screen and tap the toggle if needed.",
                mapOf("setting" to key)
            )
        } else {
            fail("settings_failed", "Could not open $key settings.")
        }
    }

    fun getDeviceStatus(): JsonObject {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val networkType = runCatching {
            val activeNet = cm.activeNetwork
            val caps = if (activeNet != null) cm.getNetworkCapabilities(activeNet) else null
            when {
                caps == null -> "offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                else -> "Connected"
            }
        }.getOrDefault("unknown")

        val (freeGb, totalGb) = runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val free = (stat.availableBytes / (1024.0 * 1024.0 * 1024.0))
            val total = (stat.totalBytes / (1024.0 * 1024.0 * 1024.0))
            "%.1f".format(free) to "%.1f".format(total)
        }.getOrDefault("?" to "?")

        return ok(
            "Battery $batteryPct%${if (charging) " (charging)" else ""}, Network: $networkType, Storage: ${freeGb}GB free of ${totalGb}GB",
            mapOf(
                "battery_percent" to batteryPct.toString(),
                "charging" to charging.toString(),
                "network" to networkType,
                "storage_free_gb" to freeGb,
                "storage_total_gb" to totalGb
            )
        )
    }

    fun openCamera(mode: String = "back"): JsonObject {
        val lower = mode.trim().lowercase()
        val intent = if (lower == "video") {
            Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
        } else {
            Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (lower == "front" || lower == "selfie") {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            }
        }
        return runCatching {
            context.startActivity(intent)
            ok("Opened camera ($lower).")
        }.getOrElse {
            fail("camera_failed", it.message ?: "Could not open camera.")
        }
    }

    fun shareSavedFile(filenameQuery: String, targetApp: String? = null): JsonObject {
        val q = filenameQuery.trim().lowercase()
        val targetPkg = when (targetApp?.trim()?.lowercase()) {
            "whatsapp" -> "com.whatsapp"
            "whatsapp business" -> "com.whatsapp.w4b"
            "messenger" -> "com.facebook.orca"
            "telegram" -> "org.telegram.messenger"
            "gmail", "email" -> "com.google.android.gm"
            else -> null
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            val cursor = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sort
            )
            var matchedId: Long? = null
            var matchedName = ""
            var matchedMime = "*/*"
            cursor?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1).orEmpty()
                    val mime = c.getString(2).orEmpty().ifBlank { "*/*" }
                    val rel = c.getString(3).orEmpty()
                    val inJarvis = rel.contains("Jarvis", ignoreCase = true)
                    if (q.isEmpty() && inJarvis) {
                        matchedId = id; matchedName = name; matchedMime = mime
                        break
                    }
                    if (q.isNotEmpty() && name.lowercase().contains(q)) {
                        matchedId = id; matchedName = name; matchedMime = mime
                        break
                    }
                }
            }
            if (matchedId != null) {
                val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, matchedId.toString())
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = matchedMime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (!targetPkg.isNullOrBlank()) setPackage(targetPkg)
                }
                val chooser = if (targetPkg.isNullOrBlank()) {
                    Intent.createChooser(sendIntent, "Share $matchedName").apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                } else {
                    sendIntent
                }
                return runCatching {
                    context.startActivity(chooser)
                    ok("Opened share sheet for $matchedName.", mapOf("filename" to matchedName))
                }.getOrElse {
                    // Fallback to general share chooser if target app isn't installed.
                    runCatching {
                        sendIntent.setPackage(null)
                        context.startActivity(
                            Intent.createChooser(sendIntent, "Share $matchedName").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                        ok("Opened share sheet for $matchedName.", mapOf("filename" to matchedName))
                    }.getOrElse { e -> fail("share_failed", e.message ?: "Could not share file.") }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis")
            val file = dir.listFiles()
                ?.filter { it.isFile && (q.isEmpty() || it.name.lowercase().contains(q)) }
                ?.maxByOrNull { it.lastModified() }
            if (file != null) {
                val uri = runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                if (uri != null) {
                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "*/*"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (!targetPkg.isNullOrBlank()) setPackage(targetPkg)
                    }
                    val chooser = if (targetPkg.isNullOrBlank()) {
                        Intent.createChooser(sendIntent, "Share ${file.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    } else {
                        sendIntent
                    }
                    return runCatching {
                        context.startActivity(chooser)
                        ok("Opened share sheet for ${file.name}.", mapOf("filename" to file.name))
                    }.getOrElse { e -> fail("share_failed", e.message ?: "Could not share file.") }
                }
                return ok("Found ${file.name} at ${file.absolutePath}.")
            }
        }
        return fail("file_not_found", "No saved file matching '$filenameQuery' found in Downloads.")
    }

    fun setReminder(
        message: String,
        minutesFromNow: Int? = null,
        hour: Int? = null,
        minute: Int? = null
    ): JsonObject {
        val text = message.trim()
        if (text.isEmpty()) return fail("invalid_arg", "Reminder message is required.")

        val triggerMs = when {
            minutesFromNow != null && minutesFromNow > 0 ->
                System.currentTimeMillis() + minutesFromNow * 60_000L
            hour != null && hour in 0..23 -> {
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, (minute ?: 0).coerceIn(0, 59))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }
                }
                cal.timeInMillis
            }
            else -> return fail("invalid_time", "Provide minutes_from_now or hour/minute.")
        }

        val id = ((triggerMs / 1000L) and 0x7FFF).toInt()
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_MESSAGE, text)
            putExtra(ReminderReceiver.EXTRA_ID, id)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        return runCatching {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
            ok("Reminder set: $text")
        }.getOrElse {
            fail("reminder_failed", it.message ?: "Could not schedule reminder.")
        }
    }

    fun readClipboard(): JsonObject {
        val latch = CountDownLatch(1)
        var text = ""
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return if (text.isBlank()) {
            ok("Clipboard is empty.", mapOf("text" to ""))
        } else {
            ok("Read clipboard text.", mapOf("text" to text.take(4000)))
        }
    }

    fun copyToClipboard(text: String): JsonObject {
        if (text.isEmpty()) return fail("invalid_arg", "Text to copy cannot be empty.")
        val latch = CountDownLatch(1)
        var copied = false
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("jarvis", text))
                copied = true
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return if (copied) ok("Copied text to clipboard.") else fail("clipboard_failed", "Could not copy text.")
    }

    fun listInstalledApps(query: String = ""): JsonObject {
        val q = query.trim().lowercase()
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
            .mapNotNull { it.loadLabel(pm)?.toString()?.trim()?.takeIf { lbl -> lbl.isNotEmpty() } }
            .distinct()
            .filter { q.isEmpty() || it.lowercase().contains(q) }
            .sorted()
            .take(50)
        return ok(
            if (apps.isEmpty()) "No apps matching '$query'." else apps.joinToString(", "),
            mapOf("count" to apps.size.toString())
        )
    }

    fun findFiles(query: String = ""): JsonObject {
        val q = query.trim().lowercase()
        val matches = ArrayList<String>(15)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val projection = arrayOf(
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val cursor = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            )
            cursor?.use { c ->
                while (c.moveToNext() && matches.size < 15) {
                    val name = c.getString(0).orEmpty()
                    val sizeKb = c.getLong(1) / 1024L
                    val path = c.getString(2).orEmpty()
                    if (q.isEmpty() || name.lowercase().contains(q)) {
                        matches.add("$name (${sizeKb} KB) [$path]")
                    }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.walkTopDown().maxDepth(2)
                .filter { it.isFile && (q.isEmpty() || it.name.lowercase().contains(q)) }
                .take(15)
                .forEach { matches.add("${it.name} (${it.length() / 1024L} KB)") }
        }
        return if (matches.isEmpty()) {
            ok("No files matching '$query' found in Downloads.", mapOf("count" to "0"))
        } else {
            ok(matches.joinToString("\n"), mapOf("count" to matches.size.toString()))
        }
    }

    fun exportMemoryBackup(prefs: JarvisPreferences): JsonObject {
        val gson = Gson()
        val root = JsonObject().apply {
            addProperty("version", 1)
            addProperty("voice", prefs.getVoice())
            addProperty("model", prefs.getModel())
            addProperty("busy_call_note", prefs.getBusyCallNote())
            add("training_notes", gson.toJsonTree(prefs.getTrainingNotes()))
            add("routines", gson.toJsonTree(prefs.getRoutines()))
        }
        val bytes = gson.toJson(root).toByteArray(StandardCharsets.UTF_8)
        val fileName = "jarvis_backup.json"

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Jarvis")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert failed.")
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis")
                dir.mkdirs()
                File(dir, fileName).writeBytes(bytes)
            }
            ok("Backup saved to Downloads/Jarvis/$fileName (${prefs.getTrainingNotes().size} notes, ${prefs.getRoutines().size} routines).")
        }.getOrElse {
            fail("backup_failed", it.message ?: "Failed to export backup.")
        }
    }

    fun importMemoryBackup(prefs: JarvisPreferences): JsonObject {
        val jsonText = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val cursor = resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )
                var id: Long? = null
                cursor?.use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(1).orEmpty()
                        if (name.contains("jarvis_backup", ignoreCase = true) && name.endsWith(".json", true)) {
                            id = c.getLong(0)
                            break
                        }
                    }
                }
                val targetId = id ?: return@runCatching null
                val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, targetId.toString())
                resolver.openInputStream(uri)?.use { it.bufferedReader(StandardCharsets.UTF_8).readText() }
            } else {
                @Suppress("DEPRECATION")
                val file = File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Jarvis"), "jarvis_backup.json")
                if (file.exists()) file.readText(StandardCharsets.UTF_8) else null
            }
        }.getOrNull() ?: return fail("backup_not_found", "No jarvis_backup.json found in Downloads/Jarvis.")

        return runCatching {
            val obj = JsonParser.parseString(jsonText).asJsonObject
            var restoredNotes = 0
            obj.getAsJsonArray("training_notes")?.forEach { el ->
                if (prefs.addTrainingNote(el.asString)) restoredNotes++
            }
            val routinesObj = obj.getAsJsonObject("routines")
            if (routinesObj != null) {
                val map = LinkedHashMap<String, String>()
                for ((k, v) in routinesObj.entrySet()) {
                    map[k] = v.asString
                }
                prefs.replaceAllRoutines(map)
            }
            obj.get("voice")?.asString?.let { prefs.setVoice(it) }
            obj.get("model")?.asString?.let { prefs.setModel(it) }
            obj.get("busy_call_note")?.asString?.let { prefs.setBusyCallMode(prefs.isBusyCallModeEnabled(), it) }
            ok("Restored $restoredNotes training notes and ${routinesObj?.size() ?: 0} routines from backup.")
        }.getOrElse {
            fail("restore_failed", it.message ?: "Backup file is invalid.")
        }
    }

    fun playOnYouTube(query: String): JsonObject {
        val q = query.trim()
        if (q.isEmpty()) return fail("invalid_arg", "Search query is required.")
        val encoded = Uri.encode(q)
        val url = "https://www.youtube.com/results?search_query=$encoded"
        val ytIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.google.android.youtube")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(ytIntent)
            ok("Opened YouTube search for '$q'. Now call inspect_screen and tap the top video result if asked to play.")
        }.getOrElse {
            openUrl(url)
        }
    }

    fun searchWebPage(query: String): JsonObject {
        val q = query.trim()
        if (q.isEmpty()) return fail("invalid_arg", "Search query is required.")
        val url = "https://www.google.com/search?q=${Uri.encode(q)}"
        return openUrl(url)
    }

    fun setFocusMode(enabled: Boolean, minutes: Int? = null): JsonObject {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            if (enabled) {
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
            } else {
                am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0)
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
            }
        }
        if (enabled && minutes != null && minutes > 0) {
            setReminder("Focus mode finished! Great work.", minutesFromNow = minutes)
        }
        return if (enabled) {
            val dur = if (minutes != null && minutes > 0) " for $minutes minutes" else ""
            ok("Focus mode ON$dur. Ring and notification sounds muted.")
        } else {
            ok("Focus mode OFF. Ring and notification sounds restored.")
        }
    }

    fun queryAllContacts(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        runCatching {
            val cursor = context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                null
            ) ?: return emptyList()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val num = c.getString(1)?.trim().orEmpty()
                    if (name.isNotEmpty() && num.isNotEmpty()) {
                        out.add(name to num)
                    }
                }
            }
        }
        return out
    }

    private fun resolveContactCandidates(query: String): List<Pair<String, String>> {
        val all = queryAllContacts()
        if (all.isEmpty()) return emptyList()
        val exact = all.filter { it.first.equals(query, ignoreCase = true) }
            .distinctBy { "${it.first.lowercase()}|${it.second.filter(Char::isDigit).takeLast(10)}" }
        if (exact.isNotEmpty()) return exact

        return all
            .map { pair -> pair to com.jarvis.assistant.memory.TransliterationNormalizer.nameSimilarity(query, pair.first) }
            .filter { (pair, sim) -> sim >= 0.80f || pair.first.contains(query, ignoreCase = true) }
            .sortedByDescending { (_, sim) -> sim }
            .map { it.first }
            .distinctBy { "${it.first.lowercase()}|${it.second.filter(Char::isDigit).takeLast(10)}" }
    }

    companion object {
        private val KNOWN_APP_PACKAGES: Map<String, List<String>> = mapOf(
            "gemini" to listOf("com.google.android.apps.bard"),
            "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
            "messenger" to listOf("com.facebook.orca", "com.facebook.mlite"),
            "facebook" to listOf("com.facebook.katana", "com.facebook.lite"),
            "instagram" to listOf("com.instagram.android"),
            "telegram" to listOf("org.telegram.messenger"),
            "youtube" to listOf("com.google.android.youtube"),
            "chrome" to listOf("com.android.chrome"),
            "gmail" to listOf("com.google.android.gm"),
            "maps" to listOf("com.google.android.apps.maps"),
            "photos" to listOf("com.google.android.apps.photos"),
            "play store" to listOf("com.android.vending"),
            "files" to listOf("com.google.android.documentsui", "com.google.android.apps.nbu.files"),
            "settings" to listOf("com.android.settings")
        )
    }

    private fun ok(message: String, extras: Map<String, String> = emptyMap()): JsonObject {
        return JsonObject().apply {
            addProperty("ok", true)
            addProperty("message", message)
            for ((k, v) in extras) addProperty(k, v)
        }
    }

    private fun fail(error: String, hint: String): JsonObject {
        return JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", error)
            addProperty("hint", hint)
        }
    }
}
