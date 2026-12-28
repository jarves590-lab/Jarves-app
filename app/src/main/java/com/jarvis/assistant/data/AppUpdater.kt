package com.jarvis.assistant.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionName: String,
    val commitSha: String,
    val apkUrl: String,
    val notes: String = ""
)

sealed class UpdateUiState {
    data object Hidden : UpdateUiState()
    data class Available(val info: UpdateInfo) : UpdateUiState()
    data class Downloading(val info: UpdateInfo, val progressPct: Int) : UpdateUiState()
    data class Error(val info: UpdateInfo, val message: String) : UpdateUiState()
}

/**
 * Owner-controlled GitHub Releases OTA updater:
 * - On app start, fetches version.json directly from the GitHub Releases `latest` tag
 *   (no API rate limit).
 * - Whenever the owner pushes an update and GitHub Actions publishes a newer commitSha,
 *   every installed phone automatically displays a 1-tap Update banner, downloads the APK
 *   with live progress, and launches Android's official package installer via FileProvider.
 */
class AppUpdater(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Hidden)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    suspend fun checkForUpdate() = withContext(Dispatchers.IO) {
        val remote = runCatching { fetchVersionJson() }.getOrNull() ?: return@withContext
        val installedSha = prefs.getString(KEY_INSTALLED_SHA, null)

        // First install on this device: record current published SHA as baseline
        // OR if user updated outside the app, let newer release show cleanly when SHA differs.
        if (installedSha == null) {
            prefs.edit().putString(KEY_INSTALLED_SHA, remote.commitSha).apply()
            return@withContext
        }

        if (remote.commitSha.isNotBlank() && remote.commitSha != installedSha) {
            val dismissed = prefs.getString(KEY_DISMISSED_SHA, null)
            if (dismissed != remote.commitSha) {
                _state.value = UpdateUiState.Available(remote)
            }
        }
    }

    fun dismiss(info: UpdateInfo) {
        prefs.edit().putString(KEY_DISMISSED_SHA, info.commitSha).apply()
        _state.value = UpdateUiState.Hidden
    }

    suspend fun downloadAndInstall(info: UpdateInfo) = withContext(Dispatchers.IO) {
        _state.value = UpdateUiState.Downloading(info, 0)
        try {
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val outFile = File(updatesDir, "Jarvis-latest.apk")

            val req = Request.Builder().url(info.apkUrl).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    _state.value = UpdateUiState.Error(info, "Download failed (HTTP ${resp.code})")
                    return@withContext
                }
                val body = resp.body ?: run {
                    _state.value = UpdateUiState.Error(info, "Empty update package")
                    return@withContext
                }
                val total = body.contentLength()
                var readTotal = 0L
                val buf = ByteArray(16 * 1024)
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            readTotal += n
                            if (total > 0L) {
                                val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    _state.value = UpdateUiState.Downloading(info, pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (!outFile.exists() || outFile.length() < 100_000L) {
                _state.value = UpdateUiState.Error(info, "APK file incomplete")
                return@withContext
            }

            prefs.edit().putString(KEY_INSTALLED_SHA, info.commitSha).apply()
            _state.value = UpdateUiState.Hidden

            withContext(Dispatchers.Main) {
                launchInstaller(outFile)
            }
        } catch (t: Throwable) {
            _state.value = UpdateUiState.Error(info, t.message?.take(48) ?: "Update error")
        }
    }

    private fun launchInstaller(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appContext.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { appContext.startActivity(permIntent) }
            return
        }
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { appContext.startActivity(installIntent) }
    }

    private fun fetchVersionJson(): UpdateInfo? {
        val req = Request.Builder()
            .url(VERSION_JSON_URL)
            .header("Cache-Control", "no-cache")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val raw = resp.body?.string()?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val obj = JSONObject(raw)
            val sha = obj.optString("commitSha", "").trim()
            val apkUrl = obj.optString("apkUrl", DEFAULT_APK_URL).trim()
            val versionName = obj.optString("versionName", "latest").trim()
            val notes = obj.optString("notes", "").trim()
            if (sha.isEmpty() || apkUrl.isEmpty()) return null
            return UpdateInfo(
                versionName = versionName,
                commitSha = sha,
                apkUrl = apkUrl,
                notes = notes
            )
        }
    }

    companion object {
        private const val PREFS_NAME = "jarvis_ota_updater"
        private const val KEY_INSTALLED_SHA = "installed_sha"
        private const val KEY_DISMISSED_SHA = "dismissed_sha"
        private const val VERSION_JSON_URL =
            "https://github.com/jarves590-lab/Jarves-app/releases/download/latest/version.json"
        private const val DEFAULT_APK_URL =
            "https://github.com/jarves590-lab/Jarves-app/releases/download/latest/Jarvis-debug.apk"
    }
}
