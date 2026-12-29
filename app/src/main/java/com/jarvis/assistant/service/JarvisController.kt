package com.jarvis.assistant.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.live.LiveVoiceSession
import com.jarvis.assistant.tools.ToolDispatcher
import com.jarvis.assistant.ui.orb.OrbState
import com.jarvis.assistant.wake.WakeWordEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

/**
 * Serializes all microphone transitions so only WakeWordEngine OR LiveVoiceSession owns the mic.
 */
class JarvisController private constructor(context: Context) {

    private val appContext = context.applicationContext
    val prefs = JarvisPreferences(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val micExecutor = Executors.newSingleThreadExecutor()

    private val wakeWordEngine = WakeWordEngine(appContext, prefs)
    private val toolDispatcher = ToolDispatcher(
        context = appContext,
        prefs = prefs,
        onVoiceSwitched = {
            activeSession?.requestVoiceReconnect()
        },
        onPauseRequested = {
            pauseForConversation()
        },
        onLeaveRequested = {
            leaveSessionAndReleaseMic()
        },
        onScreenshotCaptured = { jpegB64 ->
            activeSession?.sendVisionFrame(jpegB64)
        }
    )

    @Volatile
    private var busyCallSessionActive = false
    @Volatile
    private var userSimCallActive = false

    private val _orbState = MutableStateFlow(OrbState.STANDBY)
    val orbState: StateFlow<OrbState> = _orbState.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _transientError = MutableStateFlow<String?>(null)
    val transientError: StateFlow<String?> = _transientError.asStateFlow()

    private val _phoneTaskRunning = MutableStateFlow(false)
    val phoneTaskRunning: StateFlow<Boolean> = _phoneTaskRunning.asStateFlow()

    @Volatile
    private var activeSession: LiveVoiceSession? = null
    @Volatile
    private var wakeRequiredAfterPause = false
    @Volatile
    private var fullLeaveRequested = false
    private var errorClearJob: Job? = null

    fun syncWakeWordServiceState() {
        val shouldRun = prefs.isWakeWordEnabled() && hasRecordAudioPermission()
        if (shouldRun) {
            if (!JarvisForegroundService.isRunningInForeground) {
                runCatching {
                    val intent = Intent(appContext, JarvisForegroundService::class.java)
                    ContextCompat.startForegroundService(appContext, intent)
                }.onFailure {
                    showTransientError("allow background mic in settings")
                }
            }
            ensureWakeListeningIfStandby()
        } else {
            stopWakeWordOnly()
            if (activeSession == null) {
                appContext.stopService(Intent(appContext, JarvisForegroundService::class.java))
            }
        }
    }

    fun ensureWakeListeningIfStandby() {
        micExecutor.execute {
            if (activeSession != null) return@execute
            if (!prefs.isWakeWordEnabled() || !hasRecordAudioPermission()) {
                wakeWordEngine.stopSync()
                return@execute
            }
            if (!wakeWordEngine.isRunning()) {
                wakeWordEngine.start(
                    onWakeDetected = { onWakePhraseDetected() },
                    onError = { err -> showTransientError(err) },
                    onWakeWithAudio = { tail -> onWakePhraseDetected(tail) }
                )
            }
        }
    }

    fun stopWakeWordOnly() {
        micExecutor.execute {
            wakeWordEngine.stopSync()
        }
    }

    fun toggleManualSession() {
        micExecutor.execute {
            wakeRequiredAfterPause = false
            fullLeaveRequested = false
            val running = activeSession
            if (running != null) {
                if (running.isQuietPaused()) {
                    running.setQuietPaused(false)
                } else {
                    running.stop()
                }
                return@execute
            }
            if (!hasRecordAudioPermission()) {
                showTransientError("mic permission needed")
                return@execute
            }
            if (prefs.getApiKey().isNullOrBlank()) {
                showTransientError("add your api key in settings")
                return@execute
            }
            val wasWakeRunning = wakeWordEngine.isRunning()
            wakeWordEngine.stopSync()
            if (wasWakeRunning) {
                runCatching { Thread.sleep(120L) } // Let OEM audio HAL cleanly release mic.
            }
            startLiveSessionInternal()
        }
    }

    fun leaveSessionAndReleaseMic() {
        wakeRequiredAfterPause = false
        fullLeaveRequested = true
        scope.launch {
            // Wait briefly for the goodbye reply to begin, then wait until full audio finishes playing.
            delay(1_800L)
            micExecutor.execute {
                val session = activeSession
                session?.awaitPlaybackDrain(10_000L)
                runCatching { Thread.sleep(350L) }
                session?.stop()
                activeSession = null
                wakeWordEngine.stopSync()
                _orbState.value = OrbState.STANDBY
                _audioLevel.value = 0f
                _phoneTaskRunning.value = false
                runCatching {
                    appContext.stopService(Intent(appContext, JarvisForegroundService::class.java))
                }
            }
        }
    }

    fun pauseForConversation() {
        fullLeaveRequested = false
        wakeRequiredAfterPause = true
        val running = activeSession
        if (running != null) {
            // Stay connected to the live session in quiet/muted mode instead of disconnecting!
            running.setQuietPaused(true)
        } else {
            activeSession?.mutePlayback()
        }
    }

    fun cancelActiveTask() {
        toolDispatcher.cancel()
        _phoneTaskRunning.value = false
        JarvisForegroundService.updateNotificationState(appContext, taskRunning = false)
    }

    fun stopAll() {
        micExecutor.execute {
            activeSession?.stop()
            activeSession = null
            wakeWordEngine.stopSync()
            _orbState.value = OrbState.STANDBY
            _audioLevel.value = 0f
            _phoneTaskRunning.value = false
            updateFloatingStatusOrb(OrbState.STANDBY, false)
        }
    }

    private fun onWakePhraseDetected() {
        onWakePhraseDetected(null)
    }

    private fun onWakePhraseDetected(capturedTail: ByteArray?) {
        micExecutor.execute {
            wakeRequiredAfterPause = false
            wakeWordEngine.stopSync()
            if (prefs.getApiKey().isNullOrBlank()) {
                showTransientError("add your api key in settings")
                if (prefs.isWakeWordEnabled() && hasRecordAudioPermission()) {
                    wakeWordEngine.start(
                        onWakeDetected = { onWakePhraseDetected(null) },
                        onError = { err -> showTransientError(err) }
                    )
                }
                return@execute
            }
            startLiveSessionInternal(preRollAudio = capturedTail)
        }
    }

    @SuppressLint("MissingPermission")
    fun onIncomingCallWhileBusy() {
        if (!prefs.isBusyCallModeEnabled()) return
        val hasAnswer = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ANSWER_PHONE_CALLS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAnswer) {
            showTransientError("grant phone call permission to answer")
            return
        }
        scope.launch {
            delay(1_200L) // Let ringing settle briefly before auto-answering.
            runCatching {
                val tm = appContext.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                @Suppress("DEPRECATION")
                tm.acceptRingingCall()
            }
            delay(900L)
            enableSpeakerphoneForCall()
            busyCallSessionActive = true
            micExecutor.execute {
                wakeWordEngine.stopSync()
                if (activeSession == null && hasRecordAudioPermission() && !prefs.getApiKey().isNullOrBlank()) {
                    startLiveSessionInternal(isBusyCall = true)
                }
            }
        }
    }

    fun onVoipCallAnsweredWhileBusy() {
        if (!prefs.isBusyCallModeEnabled()) return
        scope.launch {
            delay(1_000L) // Let WhatsApp/Messenger connect audio before turning on speakerphone.
            enableSpeakerphoneForCall()
            busyCallSessionActive = true
            micExecutor.execute {
                wakeWordEngine.stopSync()
                if (activeSession == null && hasRecordAudioPermission() && !prefs.getApiKey().isNullOrBlank()) {
                    startLiveSessionInternal(isBusyCall = true)
                }
            }
        }
    }

    /**
     * Called when an incoming WhatsApp/Messenger/Telegram/IMO/Instagram call is answered
     * via Social Call Auto-Answer (Busy Call Mode OFF). Starts a live voice session where
     * Jarvis speaks on the owner's behalf using the owner's trained voice & personality.
     */
    fun onSocialCallAnswered() {
        scope.launch {
            delay(1_000L) // Let WhatsApp/Messenger connect audio before turning on speakerphone.
            enableSpeakerphoneForCall()
            busyCallSessionActive = true
            micExecutor.execute {
                wakeWordEngine.stopSync()
                if (activeSession == null && hasRecordAudioPermission() && !prefs.getApiKey().isNullOrBlank()) {
                    startLiveSessionInternal(isBusyCall = false, forceSocialAnswer = true)
                }
            }
        }
    }

    fun onUserSimCallStateChanged(inCall: Boolean) {
        userSimCallActive = inCall
        if (inCall && !busyCallSessionActive) {
            val current = activeSession
            if (current != null && !current.isSilentInCallSession()) {
                // Immediately mute and move Jarvis into silent standby whenever the user is on a phone call.
                pauseForConversation()
            }
        } else if (!inCall && !busyCallSessionActive) {
            // SIM call ended: wait briefly for OEM telecom audio HAL to release MODE_IN_CALL,
            // then restore live session playback OR force-restart WakeWordEngine so "Hey Jarvis"
            // works immediately after every call.
            scope.launch {
                delay(850L)
                if (userSimCallActive) return@launch
                micExecutor.execute {
                    wakeRequiredAfterPause = false
                    val running = activeSession
                    if (running != null) {
                        if (running.isQuietPaused()) {
                            running.setQuietPaused(false)
                        }
                    } else if (prefs.isWakeWordEnabled() && hasRecordAudioPermission()) {
                        wakeWordEngine.stopSync()
                        wakeWordEngine.start(
                            onWakeDetected = { onWakePhraseDetected() },
                            onError = { err -> showTransientError(err) },
                            onWakeWithAudio = { tail -> onWakePhraseDetected(tail) }
                        )
                    }
                }
            }
        }
    }

    fun onCallEndedWhileBusy() {
        if (!busyCallSessionActive) return
        busyCallSessionActive = false
        micExecutor.execute {
            activeSession?.stop()
        }
    }

    private fun enableSpeakerphoneForCall() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = am.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) am.setCommunicationDevice(speaker)
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            // Ensure media volume is loud enough on speakerphone for the caller to hear Jarvis.
            val maxMedia = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetMedia = (maxMedia * 0.85f).toInt().coerceAtLeast(1)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < targetMedia) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, targetMedia, 0)
            }
            val maxCall = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val targetCall = (maxCall * 0.85f).toInt().coerceAtLeast(1)
            if (am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) < targetCall) {
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, targetCall, 0)
            }
        }
    }

    private fun startLiveSessionInternal(isBusyCall: Boolean = false, forceSocialAnswer: Boolean = false, preRollAudio: ByteArray? = null) {
        if (activeSession != null) return
        // Ensure the microphone foreground service + wake lock stay active for the entire
        // live conversation so Android never revokes mic access when switching apps.
        if (hasRecordAudioPermission() && !JarvisForegroundService.isRunningInForeground) {
            runCatching {
                val intent = Intent(appContext, JarvisForegroundService::class.java)
                ContextCompat.startForegroundService(appContext, intent)
            }
        }
        val session = LiveVoiceSession(
            context = appContext,
            prefs = prefs,
            toolDispatcher = toolDispatcher,
            bypassVoiceLock = isBusyCall || forceSocialAnswer,
            isBusyCallMode = isBusyCall || forceSocialAnswer,
            forceSilentUserCallMode = !isBusyCall && !forceSocialAnswer && userSimCallActive,
            onAutoQuietForCall = { pauseForConversation() },
            onStateChanged = { state ->
                _orbState.value = state
                updateFloatingStatusOrb(state, _phoneTaskRunning.value)
            },
            onAudioLevel = { level -> _audioLevel.value = level },
            onPhoneTaskRunning = { running ->
                _phoneTaskRunning.value = running
                updateFloatingStatusOrb(_orbState.value, running)
                val monitor = JarvisAccessibilityService.instance?.liveScreenMonitor
                if (running && prefs.isLiveMonitoringEnabled()) {
                    monitor?.startVisualFeed { frameB64 ->
                        activeSession?.sendVisionFrame(frameB64)
                    }
                } else {
                    monitor?.stopVisualFeed()
                }
                if (prefs.isWakeWordEnabled()) {
                    JarvisForegroundService.updateNotificationState(appContext, taskRunning = running)
                }
            },
            onError = { err -> showTransientError(err) },
            onSessionFinished = { handleSessionFinished() }
        )
        activeSession = session
        session.start(preRollAudio = preRollAudio)
    }

    private fun handleSessionFinished() {
        micExecutor.execute {
            activeSession = null
            _orbState.value = OrbState.STANDBY
            _audioLevel.value = 0f
            _phoneTaskRunning.value = false
            updateFloatingStatusOrb(OrbState.STANDBY, false)
            val shouldWakeListen = !fullLeaveRequested &&
                (prefs.isWakeWordEnabled() || wakeRequiredAfterPause) &&
                hasRecordAudioPermission()
            fullLeaveRequested = false
            if (shouldWakeListen) {
                JarvisForegroundService.updateNotificationState(appContext, taskRunning = false)
                wakeWordEngine.start(
                    onWakeDetected = { onWakePhraseDetected() },
                    onError = { err -> showTransientError(err) }
                )
            } else {
                appContext.stopService(Intent(appContext, JarvisForegroundService::class.java))
            }
        }
    }

    private fun updateFloatingStatusOrb(state: OrbState, taskRunning: Boolean) {
        val show = state == OrbState.THINKING || taskRunning
        JarvisAccessibilityService.instance?.statusOrbOverlay?.setVisible(
            visible = show,
            isWorking = taskRunning || state == OrbState.THINKING
        )
    }

    private fun showTransientError(message: String) {
        scope.launch {
            errorClearJob?.cancel()
            _transientError.value = message.lowercase()
            errorClearJob = launch {
                delay(4_500L)
                _transientError.value = null
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        @Volatile
        private var instance: JarvisController? = null

        fun getInstance(context: Context): JarvisController {
            return instance ?: synchronized(this) {
                instance ?: JarvisController(context.applicationContext).also { instance = it }
            }
        }
    }
}
