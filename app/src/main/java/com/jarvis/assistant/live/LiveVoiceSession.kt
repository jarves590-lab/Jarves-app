package com.jarvis.assistant.live

import android.content.Context
import android.os.SystemClock
import com.google.gson.JsonObject
import com.jarvis.assistant.audio.AudioSessionRouter
import com.jarvis.assistant.audio.ChimePlayer
import com.jarvis.assistant.audio.MicRecorder
import com.jarvis.assistant.audio.PcmPlayer
import com.jarvis.assistant.data.JarvisPreferences
import com.jarvis.assistant.tools.ToolDispatcher
import com.jarvis.assistant.ui.orb.OrbState
import com.jarvis.assistant.wake.SpeakerVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages one live Gemini voice conversation, audio routing, tool loop, 10s silence timeout,
 * voice-switch reconnection, and up to 2 transient reconnect retries.
 */
class LiveVoiceSession(
    private val context: Context,
    private val prefs: JarvisPreferences,
    private val toolDispatcher: ToolDispatcher,
    private val bypassVoiceLock: Boolean = false,
    private val isBusyCallMode: Boolean = false,
    private val onStateChanged: (OrbState) -> Unit,
    private val onAudioLevel: (Float) -> Unit,
    private val onPhoneTaskRunning: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val onSessionFinished: () -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioRouter = AudioSessionRouter(context)
    private val micRecorder = MicRecorder()
    private val pcmPlayer = PcmPlayer(
        onLevel = { level ->
            if (currentState == OrbState.SPEAKING) {
                onAudioLevel(level)
            }
        },
        onPlaybackStateChanged = { playing ->
            if (playing) {
                markActivity()
                updateState(OrbState.SPEAKING)
            } else if (currentState == OrbState.SPEAKING && !toolRunning.get()) {
                markActivity()
                updateState(OrbState.LISTENING)
            }
        }
    )

    private val active = AtomicBoolean(false)
    private val userStopped = AtomicBoolean(false)
    private val toolRunning = AtomicBoolean(false)
    private val pendingVoiceReconnect = AtomicBoolean(false)
    private val pendingSetupAudio = ArrayDeque<ByteArray>()
    private val pendingSetupLock = Any()

    private val speakerVerifier = SpeakerVerifier()
    private val preRollChunks = ArrayList<ByteArray>(8)
    private var preRollBytes = 0
    @Volatile
    private var ownerVerifiedUntilMs = 0L
    @Volatile
    private var lastMicLevel = 0f

    @Volatile
    private var currentState: OrbState = OrbState.LISTENING
    @Volatile
    private var lastActivityMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var reconnectCount = 0
    @Volatile
    private var setupCompleted = false
    @Volatile
    private var resumptionHandle: String? = null
    @Volatile
    private var googleSearchEnabled = true
    @Volatile
    private var sessionFeaturesEnabled = true
    @Volatile
    private var preSetupFailures = 0
    private val greetedCaller = AtomicBoolean(false)
    private val greetedOnStart = AtomicBoolean(false)

    private var client: GeminiLiveClient? = null
    private var silenceWatchJob: Job? = null

    fun start() {
        if (!active.compareAndSet(false, true)) return
        userStopped.set(false)
        greetedCaller.set(false)
        greetedOnStart.set(false)
        googleSearchEnabled = true
        sessionFeaturesEnabled = true
        preSetupFailures = 0
        val apiKey = prefs.getApiKey()
        if (apiKey.isNullOrBlank()) {
            onError("add your api key in settings")
            stopInternal(notify = true)
            return
        }

        toolDispatcher.resetTaskState()
        audioRouter.acquire(isBusyCall = isBusyCallMode)
        if (!isBusyCallMode) {
            ChimePlayer.playConnectChime()
        }
        pcmPlayer.start(useMediaOutput = isBusyCallMode)
        updateState(OrbState.LISTENING)
        markActivity()
        // Open an initial grace window when a session starts so the very first command
        // after tapping the orb or waking Jarvis is always heard immediately.
        ownerVerifiedUntilMs = SystemClock.elapsedRealtime() + OWNER_GRACE_WINDOW_MS

        // Start WebSocket handshake immediately in parallel with mic startup.
        connectSocket(apiKey)

        val micStarted = micRecorder.start(
            preferPlainMic = isBusyCallMode,
            onChunk = { pcm ->
                if (!active.get()) return@start
                if (setupCompleted) {
                    forwardChunkIfOwner(pcm)
                } else {
                    synchronized(pendingSetupLock) {
                        if (pendingSetupAudio.size >= MAX_PENDING_SETUP_CHUNKS) {
                            pendingSetupAudio.removeFirst()
                        }
                        pendingSetupAudio.addLast(pcm)
                    }
                }
            },
            onLevel = { level ->
                lastMicLevel = level
                if (level > SPEECH_ACTIVITY_THRESHOLD) {
                    val locked = prefs.isVoiceLockEnabled() && prefs.getVoiceprint() != null
                    if (!locked || SystemClock.elapsedRealtime() <= ownerVerifiedUntilMs) {
                        markActivity()
                    }
                }
                if (currentState == OrbState.LISTENING) {
                    onAudioLevel(level)
                }
            },
            onError = { err ->
                onError(err)
                stopInternal(notify = true)
            }
        )

        if (!micStarted) {
            stopInternal(notify = true)
            return
        }
    }

    fun stop() {
        userStopped.set(true)
        toolDispatcher.cancel()
        stopInternal(notify = true)
    }

    fun requestVoiceReconnect() {
        pendingVoiceReconnect.set(true)
    }

    fun sendVisionFrame(jpegBase64: String) {
        if (active.get() && setupCompleted) {
            runCatching { client?.sendImageFrame(jpegBase64) }
        }
    }

    private fun connectSocket(apiKey: String) {
        if (!active.get()) return
        setupCompleted = false
        val newClient = GeminiLiveClient()
        client = newClient

        val prompt = PromptBuilder.build(
            userName = prefs.getUserName(),
            language = prefs.getLanguage(),
            trainingNotes = prefs.getTrainingNotes(),
            busyCallActive = isBusyCallMode,
            busyCallNote = prefs.getBusyCallNote()
        )

        newClient.connect(
            apiKey = apiKey,
            voiceName = prefs.getVoice(),
            systemInstruction = prompt,
            includeTools = true,
            resumptionHandle = resumptionHandle,
            modelName = prefs.getModel(),
            includeGoogleSearch = googleSearchEnabled,
            includeSessionFeatures = sessionFeaturesEnabled,
            listener = object : GeminiLiveClient.Listener {
                override fun onSetupComplete() {
                    setupCompleted = true
                    reconnectCount = 0
                    preSetupFailures = 0
                    markActivity()
                    // Flush any speech captured while the WebSocket was connecting
                    // so the very first command after tapping the orb is never lost.
                    val buffered = synchronized(pendingSetupLock) {
                        val copy = pendingSetupAudio.toList()
                        pendingSetupAudio.clear()
                        copy
                    }
                    for (chunk in buffered) {
                        if (!active.get()) break
                        forwardChunkIfOwner(chunk)
                    }
                    // On an auto-answered Busy Call, speak FIRST immediately so the caller
                    // never hears awkward silence waiting for someone to talk.
                    if (isBusyCallMode && greetedCaller.compareAndSet(false, true)) {
                        newClient.sendClientUserText(
                            "The incoming call was just answered. Speak FIRST right now: greet the caller warmly and naturally just like the owner (for example: 'Hello, ami ekhon ektu busy achi... bolo ki dorkar?'), ask how you can help, and listen carefully."
                        )
                    } else if (!isBusyCallMode && lastMicLevel < SPEECH_ACTIVITY_THRESHOLD && greetedOnStart.compareAndSet(false, true)) {
                        // Give an instant warm greeting right after tapping the orb so the user
                        // immediately hears feedback that Jarvis is live and listening.
                        newClient.sendClientUserText(
                            "The user just tapped to start a live call. Say a tiny 1-second warm greeting right now (like 'হ্যাঁ, বলো!' or 'আমি শুনছি।') and listen immediately."
                        )
                    }
                    if (!pcmPlayer.isPlaying() && !toolRunning.get()) {
                        updateState(OrbState.LISTENING)
                    }
                }

                override fun onAudioChunk(pcmBytes: ByteArray) {
                    if (!active.get()) return
                    markActivity()
                    pcmPlayer.enqueue(pcmBytes)
                }

                override fun onInterrupted() {
                    markActivity()
                    pcmPlayer.interrupt()
                    if (pendingVoiceReconnect.getAndSet(false)) {
                        reconnectQuietly()
                        return
                    }
                    if (!toolRunning.get()) {
                        updateState(OrbState.LISTENING)
                    }
                }

                override fun onTurnComplete() {
                    markActivity()
                    reconnectCount = 0
                    if (!pcmPlayer.isPlaying() && !toolRunning.get()) {
                        updateState(OrbState.LISTENING)
                    }
                    if (pendingVoiceReconnect.getAndSet(false)) {
                        scope.launch {
                            pcmPlayer.awaitDrain(6_000L)
                            if (active.get() && !userStopped.get()) reconnectQuietly()
                        }
                    }
                }

                override fun onInputTranscription(text: String) {
                    markActivity()
                }

                override fun onToolCalls(calls: List<GeminiLiveClient.FunctionCallItem>) {
                    handleToolCalls(calls)
                }

                override fun onGoAway() {
                    if (active.get() && !userStopped.get()) reconnectQuietly()
                }

                override fun onSessionResumptionHandle(handle: String) {
                    resumptionHandle = handle
                }

                override fun onClosed(code: Int, reason: String) {
                    if (client !== newClient) return
                    if (!active.get() || userStopped.get()) return
                    // If server rejected the setup payload BEFORE setupComplete (e.g. ws 1007/1008),
                    // progressively step down optional features instead of looping stuck on "listening".
                    if (!setupCompleted) {
                        handlePreSetupDrop(code, reason)
                        return
                    }
                    // After setup succeeded, auto-reconnect indefinitely across unlimited live sessions.
                    val backoffMs = (400L * (reconnectCount + 1)).coerceAtMost(3_000L)
                    reconnectCount++
                    scope.launch {
                        delay(backoffMs)
                        if (active.get() && !userStopped.get()) reconnectQuietly()
                    }
                }

                override fun onFailure(errorSummary: String, isTransient: Boolean) {
                    if (client !== newClient) return
                    if (!active.get() || userStopped.get()) return
                    if (!setupCompleted) {
                        handlePreSetupDrop(-1, errorSummary)
                        return
                    }
                    if (isTransient) {
                        val backoffMs = (400L * (reconnectCount + 1)).coerceAtMost(3_000L)
                        reconnectCount++
                        scope.launch {
                            delay(backoffMs)
                            if (active.get() && !userStopped.get()) reconnectQuietly()
                        }
                    } else if (resumptionHandle != null && reconnectCount < 2) {
                        // Retry once with a fresh handle in case the old resumption handle expired.
                        resumptionHandle = null
                        reconnectCount++
                        scope.launch {
                            delay(500L)
                            if (active.get() && !userStopped.get()) reconnectQuietly()
                        }
                    } else {
                        onError(errorSummary)
                        stopInternal(notify = true)
                    }
                }
            }
        )
    }

    private fun handleToolCalls(calls: List<GeminiLiveClient.FunctionCallItem>) {
        scope.launch {
            toolRunning.set(true)
            markActivity()
            updateState(OrbState.THINKING)

            val hasPhoneTask = calls.any { toolDispatcher.isPhoneTaskTool(it.name) }
            if (hasPhoneTask) {
                onPhoneTaskRunning(true)
            }

            val responses = ArrayList<Pair<GeminiLiveClient.FunctionCallItem, JsonObject>>(calls.size)
            try {
                for (call in calls) {
                    if (!active.get()) break
                    val result = toolDispatcher.dispatch(call.name, call.args)
                    responses.add(call to result)
                    markActivity()
                }
            } finally {
                toolRunning.set(false)
                if (hasPhoneTask) {
                    onPhoneTaskRunning(false)
                }
            }

            if (active.get() && responses.isNotEmpty()) {
                // If socket is mid-reconnect when a tool finishes, wait briefly so the answer is never dropped.
                var waitMs = 0L
                while (active.get() && (!setupCompleted || client == null) && waitMs < 4_000L) {
                    delay(100L)
                    waitMs += 100L
                }
                if (active.get() && client != null) {
                    runCatching { client?.sendToolResponses(responses) }
                }
                if (!pcmPlayer.isPlaying()) {
                    updateState(OrbState.LISTENING)
                }
            }
        }
    }

    private fun handlePreSetupDrop(code: Int, reason: String) {
        preSetupFailures++
        when {
            resumptionHandle != null -> {
                // First try clearing a potentially stale resumption handle.
                resumptionHandle = null
            }
            googleSearchEnabled -> {
                // Next try dropping googleSearch (some Live preview models reject googleSearch + tools together).
                googleSearchEnabled = false
            }
            sessionFeaturesEnabled -> {
                // Next try minimal setup without compression/resumption flags if the model rejects them.
                sessionFeaturesEnabled = false
            }
            preSetupFailures >= 6 -> {
                val note = if (code > 0) "ws $code ${reason.take(28)}".trim() else reason.take(36)
                onError(note.ifBlank { "connection rejected" }.lowercase())
                stopInternal(notify = true)
                return
            }
        }
        val backoffMs = (300L * preSetupFailures).coerceAtMost(1_500L)
        scope.launch {
            delay(backoffMs)
            if (active.get() && !userStopped.get()) reconnectQuietly()
        }
    }

    private fun reconnectQuietly() {
        val apiKey = prefs.getApiKey() ?: return
        client?.close(1000, "reconnect")
        client = null
        if (active.get()) {
            connectSocket(apiKey)
        }
    }

    private fun stopInternal(notify: Boolean) {
        if (!active.getAndSet(false)) return
        silenceWatchJob?.cancel()
        silenceWatchJob = null
        resumptionHandle = null
        synchronized(pendingSetupLock) { pendingSetupAudio.clear() }
        runCatching { client?.close(1000, "session_end") }
        client = null
        micRecorder.stop()
        pcmPlayer.stop()
        audioRouter.release()
        onPhoneTaskRunning(false)
        onAudioLevel(0f)
        if (notify) {
            onSessionFinished()
        }
    }

    private fun forwardChunkIfOwner(pcm: ByteArray) {
        val ownerPrint = if (!bypassVoiceLock && prefs.isVoiceLockEnabled()) prefs.getVoiceprint() else null
        if (ownerPrint == null) {
            client?.sendAudioChunk(pcm)
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now <= ownerVerifiedUntilMs) {
            if (lastMicLevel > SPEECH_ACTIVITY_THRESHOLD) {
                ownerVerifiedUntilMs = now + OWNER_GRACE_WINDOW_MS
            }
            client?.sendAudioChunk(pcm)
            return
        }

        // Not currently in verified window: only buffer chunks when speech is active.
        if (lastMicLevel <= SPEECH_ACTIVITY_THRESHOLD) {
            preRollChunks.clear()
            preRollBytes = 0
            return
        }

        preRollChunks.add(pcm.copyOf())
        preRollBytes += pcm.size
        if (preRollBytes >= VERIFY_MIN_BYTES) {
            val combined = ByteArray(preRollBytes)
            var off = 0
            for (c in preRollChunks) {
                System.arraycopy(c, 0, combined, off, c.size)
                off += c.size
            }
            val matched = speakerVerifier.isOwner(
                combined,
                ownerPrint,
                threshold = SpeakerVerifier.LIVE_SIMILARITY_THRESHOLD
            )
            if (matched) {
                ownerVerifiedUntilMs = now + OWNER_GRACE_WINDOW_MS
                markActivity()
                for (c in preRollChunks) {
                    client?.sendAudioChunk(c)
                }
                preRollChunks.clear()
                preRollBytes = 0
            } else {
                // Non-owner voice detected: drop oldest chunk and keep listening smoothly.
                while (preRollChunks.size > 2) {
                    val dropped = preRollChunks.removeAt(0)
                    preRollBytes -= dropped.size
                }
            }
        }
    }

    private fun markActivity() {
        lastActivityMs = SystemClock.elapsedRealtime()
    }

    private fun updateState(newState: OrbState) {
        currentState = newState
        onStateChanged(newState)
    }

    companion object {
        private const val SPEECH_ACTIVITY_THRESHOLD = 0.025f
        private const val OWNER_GRACE_WINDOW_MS = 12_000L
        private const val VERIFY_MIN_BYTES = 16_000 * 2 * 9 / 20 // ~0.45 s of 16 kHz mono PCM
        private const val MAX_PENDING_SETUP_CHUNKS = 150 // ~3.0 s of 20 ms chunks
    }
}
