package com.jarvis.assistant.live

import android.content.Context
import android.os.SystemClock
import android.util.Log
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
    private val forceSocialAnswer: Boolean = false,
    private val forceSilentUserCallMode: Boolean = false,
    private val onAutoQuietForCall: () -> Unit = {},
    private val onStateChanged: (OrbState) -> Unit,
    private val onAudioLevel: (Float) -> Unit,
    private val onPhoneTaskRunning: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
    private val onSessionFinished: () -> Unit
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioRouter = AudioSessionRouter(context)
    private val micRecorder = MicRecorder(context)
    private val pcmPlayer = PcmPlayer(
        onLevel = { level ->
            if (currentState == OrbState.SPEAKING) {
                onAudioLevel(level)
            }
        },
        onPlaybackStateChanged = { playing ->
            if (playing) {
                bargeInFrames = 0
                logEvent("TTS_START")
                markActivity()
                awaitingResponseSinceMs = 0L
                updateState(OrbState.SPEAKING)
            } else {
                lastTtsEndMs = SystemClock.elapsedRealtime()
                if (currentState == OrbState.SPEAKING && !toolRunning.get()) {
                    logEvent("TTS_END")
                    markActivity()
                    updateState(OrbState.LISTENING)
                }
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
    private val liveVoiceRing = SpeakerVerifier.PcmRingBuffer(16_000 * 2) // 1.0s rolling 16kHz PCM for owner gate
    @Volatile
    private var lastVoiceCheckMs = 0L
    @Volatile
    private var lastVoiceAllowed = true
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
    private var toolsEnabled = true
    @Volatile
    private var preSetupFailures = 0
    @Volatile
    private var consecutiveSendFailures = 0
    @Volatile
    private var vadSpeaking = false
    @Volatile
    private var lastSpeechActiveMs = 0L
    @Volatile
    private var awaitingResponseSinceMs = 0L
    @Volatile
    private var lastServerEventMs = 0L
    @Volatile
    private var silenceMutedLogged = false
    @Volatile
    private var lastTtsEndMs = 0L
    @Volatile
    private var bargeInFrames = 0
    @Volatile
    private var hadSpeechDuringSetup = false
    @Volatile
    private var inSilentUserCallMode = false
    @Volatile
    private var isSocialCallAnswerSession = false
    @Volatile
    private var sessionStartedMs = 0L
    @Volatile
    private var lastTurnLatencyMs = 0L
    @Volatile
    private var latestUserTranscript = ""
    @Volatile
    private var wakeAckJob: Job? = null
    @Volatile
    private var healthWatchJob: Job? = null
    private val greetedCaller = AtomicBoolean(false)
    private val greetedOnStart = AtomicBoolean(false)

    private var client: GeminiLiveClient? = null
    private var silenceWatchJob: Job? = null

    fun start(preRollAudio: ByteArray? = null) {
        if (!active.compareAndSet(false, true)) return
        if (preRollAudio != null && preRollAudio.isNotEmpty()) {
            val chunkSize = MicRecorder.CHUNK_BYTES
            val aligned = if (preRollAudio.size % 2 == 0) preRollAudio else preRollAudio.copyOf(preRollAudio.size - 1)
            var offset = 0
            synchronized(pendingSetupLock) {
                while (offset < aligned.size) {
                    val len = minOf(chunkSize, aligned.size - offset)
                    pendingSetupAudio.addLast(aligned.copyOfRange(offset, offset + len))
                    offset += len
                }
            }
            hadSpeechDuringSetup = true
            logEvent("PRE_ROLL_SEEDED: ${preRollAudio.size} bytes")
        }
        userStopped.set(false)
        greetedCaller.set(false)
        greetedOnStart.set(false)
        googleSearchEnabled = true
        sessionFeaturesEnabled = true
        toolsEnabled = true
        preSetupFailures = 0
        val apiKey = prefs.getApiKey()
        if (apiKey.isNullOrBlank()) {
            onError("add your api key in settings")
            stopInternal(notify = true)
            return
        }

        toolDispatcher.resetTaskState()
        audioRouter.acquire(isBusyCall = isBusyCallMode)
        inSilentUserCallMode = !isBusyCallMode &&
            (forceSilentUserCallMode || audioRouter.isPreservingExternalCall())
        isSocialCallAnswerSession = forceSocialAnswer
        sessionStartedMs = SystemClock.elapsedRealtime()
        if (!isBusyCallMode && !inSilentUserCallMode) {
            ChimePlayer.playConnectChime()
        }
        pcmPlayer.start(useMediaOutput = isBusyCallMode)
        pcmPlayer.setMuted(inSilentUserCallMode)
        // Single source of truth: show THINKING until setupCompleted confirms live socket readiness.
        updateState(OrbState.THINKING)
        markActivity()
        ownerVerifiedUntilMs = SystemClock.elapsedRealtime() + OWNER_GRACE_WINDOW_MS
        consecutiveSendFailures = 0
        vadSpeaking = false
        awaitingResponseSinceMs = 0L
        lastServerEventMs = SystemClock.elapsedRealtime()
        silenceMutedLogged = false
        lastTtsEndMs = 0L
        bargeInFrames = 0
        hadSpeechDuringSetup = false

        // Start WebSocket handshake immediately in parallel with mic startup.
        connectSocket(apiKey)
        startHealthWatchdog()

        // Hook live incoming notification listener so user can reply to messages in background ONLY while playing a game.
        com.jarvis.assistant.service.JarvisNotificationService.onIncomingMessage = { entry ->
            if (active.get() && setupCompleted && !quietPaused && !inSilentUserCallMode && !isBusyCallMode && isForegroundAppAGame()) {
                val app = entry.packageName.substringAfterLast('.')
                val sender = entry.title.ifBlank { app }
                val preview = entry.text.take(120)
                runCatching {
                    client?.sendClientUserText(
                        "[SYSTEM] User is currently in a GAME. Incoming $app message from $sender: \"$preview\". Tell the user in max 8 words who messaged and wait — if they dictate a reply, send it immediately in the background with reply_notification without leaving the game."
                    )
                }
            }
        }

        val micStarted = micRecorder.start(
            preferPlainMic = isBusyCallMode || audioRouter.isPreservingExternalCall(),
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
                val now = SystemClock.elapsedRealtime()
                if (!setupCompleted && level > SPEECH_ACTIVITY_THRESHOLD) {
                    hadSpeechDuringSetup = true
                }
                val echoSuppressed = isLoudspeakerEchoWindow(now) && level < BARGE_IN_LEVEL_THRESHOLD * 0.6f
                if (!echoSuppressed && level > SPEECH_ACTIVITY_THRESHOLD * 0.8f) {
                    if (silenceMutedLogged) {
                        silenceMutedLogged = false
                        logEvent("UNMUTE: speech detected after extended silence")
                    }
                    lastSpeechActiveMs = now
                    if (!vadSpeaking && currentState != OrbState.SPEAKING) {
                        vadSpeaking = true
                        logEvent("VAD_START")
                    }
                    markActivity()
                } else if (vadSpeaking && now - lastSpeechActiveMs >= VAD_END_SILENCE_MS) {
                    vadSpeaking = false
                    awaitingResponseSinceMs = now
                    logEvent("VAD_END -> LLM_REQUEST")
                } else if (!silenceMutedLogged && now - lastSpeechActiveMs >= EXTENDED_SILENCE_LOG_MS && currentState == OrbState.LISTENING) {
                    silenceMutedLogged = true
                    logEvent("MUTE: extended silence (>12s)")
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

    @Volatile
    private var quietPaused = false

    fun mutePlayback() {
        pcmPlayer.setMuted(true)
    }

    /**
     * Puts Jarvis into quiet/friend mode WITHOUT disconnecting the live WebSocket session.
     * Mic and connection stay alive so saying "Jarvis" or "kotha bolo" resumes immediately.
     */
    fun setQuietPaused(paused: Boolean) {
        quietPaused = paused
        if (paused) {
            wakeAckJob?.cancel()
            awaitingResponseSinceMs = 0L
            pcmPlayer.interrupt()
            pcmPlayer.setMuted(true)
            updateState(OrbState.STANDBY)
            logEvent("QUIET_PAUSE: staying connected, playback muted")
        } else {
            pcmPlayer.setMuted(inSilentUserCallMode)
            updateState(OrbState.LISTENING)
            logEvent("QUIET_RESUME: live session resumed without reconnect")
        }
    }

    fun isQuietPaused(): Boolean = quietPaused

    fun isSilentInCallSession(): Boolean = inSilentUserCallMode
    fun awaitPlaybackDrain(timeoutMs: Long = 10_000L): Boolean = pcmPlayer.awaitDrain(timeoutMs)
    fun getLastTurnLatencyMs(): Long = lastTurnLatencyMs
    fun getAudioUnderrunCount(): Int = pcmPlayer.getUnderrunCount()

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

        val vaultBlock = if (prefs.isMemoryV2Enabled()) {
            runCatching {
                com.jarvis.assistant.memory.SqliteMemoryBackend
                    .getVault(context, prefs)
                    .buildPromptMemoryBlock(latestUserTranscript)
            }.getOrDefault("")
        } else {
            ""
        }

        val prompt = PromptBuilder.build(
            userName = prefs.getUserName(),
            language = prefs.getLanguage(),
            trainingNotes = prefs.getTrainingNotes(),
            savedRoutines = prefs.getRoutines(),
            busyCallActive = isBusyCallMode,
            busyCallNote = prefs.getBusyCallNote(),
            silentUserCallActive = inSilentUserCallMode,
            isSocialCallAnswer = isSocialCallAnswerSession,
            memoryVaultBlock = vaultBlock
        )

        newClient.connect(
            apiKey = apiKey,
            voiceName = prefs.getVoice(),
            systemInstruction = prompt,
            includeTools = toolsEnabled,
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
                    val bufferedHasSpeech = hadSpeechDuringSetup || buffered.any { hasSpeechEnergy(it) }
                    // On an auto-answered call (Busy Call or Social Call Answer), speak FIRST
                    // immediately so the caller never hears awkward silence waiting for someone to talk.
                    if ((isBusyCallMode || isSocialCallAnswerSession) && greetedCaller.compareAndSet(false, true)) {
                        newClient.sendClientUserText(
                            "The incoming call was just answered. Speak FIRST right now: greet the caller warmly and naturally just like the owner, ask how you can help, and listen carefully. Reply in the same language the caller uses (Bengali, Banglish, or English)."
                        )
                    } else if (!isBusyCallMode && !isSocialCallAnswerSession && !inSilentUserCallMode && greetedOnStart.compareAndSet(false, true)) {
                        // Always give an instant warm greeting when the user taps "Start talking"
                        // or says "Jarvis" (unless on an active phone call), so minor background
                        // noise during socket connect never leaves Jarvis silent.
                        newClient.sendClientUserText(
                            "[SYSTEM] Live voice session connected. Respond RIGHT NOW with a short warm spoken greeting (like 'হ্যাঁ, বলো!' or 'আমি শুনছি!') and keep listening immediately. Do NOT call any tools for this greeting."
                        )
                    }
                    if (!pcmPlayer.isPlaying() && !toolRunning.get()) {
                        updateState(OrbState.LISTENING)
                    }
                }

                override fun onAudioChunk(pcmBytes: ByteArray) {
                    if (!active.get() || pcmBytes.size < 2 || quietPaused) return
                    val now = SystemClock.elapsedRealtime()
                    lastServerEventMs = now
                    if (awaitingResponseSinceMs != 0L) {
                        lastTurnLatencyMs = (now - awaitingResponseSinceMs).coerceAtLeast(1L)
                        logEvent("LLM_RESPONSE: audio started (MIC_TO_FIRST_AUDIO_MS=$lastTurnLatencyMs underruns=${pcmPlayer.getUnderrunCount()})")
                        Log.i("JarvisLatency", "MIC_TO_FIRST_AUDIO_MS=$lastTurnLatencyMs underruns=${pcmPlayer.getUnderrunCount()}")
                        awaitingResponseSinceMs = 0L
                    }
                    wakeAckJob?.cancel()
                    markActivity()
                    val aligned = if ((pcmBytes.size and 1) == 0) pcmBytes else pcmBytes.copyOf(pcmBytes.size - 1)
                    pcmPlayer.enqueue(aligned)
                }

                override fun onInterrupted() {
                    lastServerEventMs = SystemClock.elapsedRealtime()
                    awaitingResponseSinceMs = 0L
                    wakeAckJob?.cancel()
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
                    lastServerEventMs = SystemClock.elapsedRealtime()
                    awaitingResponseSinceMs = 0L
                    wakeAckJob?.cancel()
                    markActivity()
                    reconnectCount = 0
                    if (inSilentUserCallMode) {
                        // Stay completely silent during the call, keep WebSocket & tools 100% live
                        // for explicit commands like "call ta kete deo", "speaker barao", or "file pathao".
                        pcmPlayer.setMuted(true)
                        return
                    }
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
                    val cleaned = text.trim()
                    if (cleaned.isEmpty()) return
                    latestUserTranscript = cleaned
                    lastServerEventMs = SystemClock.elapsedRealtime()
                    if (awaitingResponseSinceMs != 0L) {
                        awaitingResponseSinceMs = lastServerEventMs
                    }
                    markActivity()
                    logEvent("STT_FINAL: $cleaned")
                    Log.i("JarvisQA", "[${System.currentTimeMillis()}] INTENT_RAW: $cleaned")

                    val normalized = cleaned.lowercase()
                        .replace(Regex("[^a-z0-9\\s]"), " ")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    val isSilencePhrase = normalized.contains("stop talking") ||
                        normalized.contains("be quiet") ||
                        normalized.contains("silence") ||
                        normalized.contains("shut up") ||
                        normalized.contains("standby") ||
                        normalized.contains("mute") ||
                        normalized.contains("chup thako") ||
                        normalized == "wait" ||
                        cleaned.contains("চুপ থাকো") ||
                        cleaned.contains("চুপ করো") ||
                        cleaned.contains("চুপ")
                    val isWakeOnly = normalized in setOf("hey jarvis", "ok jarvis", "jarvis", "hi jarvis", "hello jarvis") ||
                        cleaned.trim() == "জার্ভিস" ||
                        cleaned.trim() == "শোনো"
                    val isResumePhrase = isWakeOnly ||
                        normalized.contains("jarvis") ||
                        normalized.contains("jarves") ||
                        normalized.contains("kotha bolo") ||
                        normalized.contains("abar bolo") ||
                        normalized.contains("resume") ||
                        normalized.contains("wake up") ||
                        normalized.contains("talk to me") ||
                        cleaned.contains("জার্ভিস") ||
                        cleaned.contains("শোনো")
                    if (isSilencePhrase && !quietPaused) {
                        // Enter persistent STANDBY_SILENT_MODE immediately without disconnecting.
                        setQuietPaused(true)
                        return
                    }
                    if (quietPaused) {
                        if (isResumePhrase) {
                            setQuietPaused(false)
                        } else {
                            return
                        }
                    }
                    if (isWakeOnly && !inSilentUserCallMode) {
                        logEvent("WAKE_WORD_HIT (active session): '$normalized'")
                        wakeAckJob?.cancel()
                        wakeAckJob = scope.launch {
                            delay(2_200L)
                            // If server stayed silent after standalone "Hey Jarvis" in an active call, force a reply.
                            if (active.get() && setupCompleted && !pcmPlayer.isPlaying() && !toolRunning.get()) {
                                logEvent("TIMEOUT_RESET: forcing active wake-word ack")
                                client?.sendClientUserText(
                                    "The user just said 'Hey Jarvis' to check you are still listening. Respond immediately with a short warm acknowledgement (like 'হ্যাঁ, বলো!' or 'Yes, I'm listening!')."
                                )
                            }
                        }
                    }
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
                        val backoffMs = (500L * (reconnectCount + 1)).coerceAtMost(4_000L)
                        reconnectCount++
                        scope.launch {
                            delay(backoffMs)
                            if (active.get() && !userStopped.get()) reconnectQuietly()
                        }
                    } else if (isFatalAuthError(errorSummary)) {
                        onError(errorSummary)
                        stopInternal(notify = true)
                    } else {
                        // Never drop out of an active live session for a transient non-auth failure.
                        if (resumptionHandle != null && reconnectCount >= 1) {
                            resumptionHandle = null
                        }
                        val backoffMs = (600L * (reconnectCount + 1)).coerceAtMost(4_000L)
                        reconnectCount++
                        scope.launch {
                            delay(backoffMs)
                            if (active.get() && !userStopped.get()) reconnectQuietly()
                        }
                    }
                }
            }
        )
    }

    private fun handleToolCalls(calls: List<GeminiLiveClient.FunctionCallItem>) {
        if (quietPaused) {
            val allowedWhilePaused = calls.filter { it.name == "leave_session" || it.name == "pause_jarvis" }
            if (allowedWhilePaused.isEmpty()) return
        }
        awaitingResponseSinceMs = 0L
        wakeAckJob?.cancel()
        lastServerEventMs = SystemClock.elapsedRealtime()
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

    private fun isFatalAuthError(summary: String): Boolean {
        val s = summary.lowercase()
        return s.contains("http 401") || s.contains("http 403") || s.contains("api key")
    }

    private fun handlePreSetupDrop(code: Int, reason: String) {
        preSetupFailures++
        when {
            isFatalAuthError(reason) && preSetupFailures >= 2 -> {
                onError(reason.take(36).ifBlank { "invalid api key" }.lowercase())
                stopInternal(notify = true)
                return
            }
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
            toolsEnabled -> {
                // Final fallback: connect voice-only without tools if the model rejects any tool schema.
                toolsEnabled = false
                logEvent("SETUP_FALLBACK: retrying voice-only without tool declarations")
            }
            preSetupFailures >= 10 -> {
                // Keep retrying quietly instead of kicking the user out of their live session.
                preSetupFailures = 6
                val note = if (code > 0) "reconnecting ($code)" else "reconnecting…"
                onError(note)
                scope.launch {
                    delay(3_500L)
                    if (active.get() && !userStopped.get()) reconnectQuietly()
                }
                return
            }
        }
        val backoffMs = (350L * preSetupFailures).coerceAtMost(2_500L)
        scope.launch {
            delay(backoffMs)
            if (active.get() && !userStopped.get()) reconnectQuietly()
        }
    }

    private fun reconnectQuietly() {
        val apiKey = prefs.getApiKey() ?: return
        logEvent("RECONNECT: re-establishing live WebSocket")
        updateState(OrbState.THINKING)
        awaitingResponseSinceMs = 0L
        consecutiveSendFailures = 0
        vadSpeaking = false
        client?.close(1000, "reconnect")
        client = null
        if (active.get() && !userStopped.get()) {
            connectSocket(apiKey)
        }
    }

    private fun startHealthWatchdog() {
        healthWatchJob?.cancel()
        healthWatchJob = scope.launch {
            var externalCallConfirmTicks = 0
            while (isActive && active.get() && !userStopped.get()) {
                delay(1_000L)
                val now = SystemClock.elapsedRealtime()

                // 1) Keep Jarvis connected during WhatsApp/Messenger/Instagram/SIM calls,
                // muting playback ONLY so Jarvis stays completely silent while remaining ready
                // to execute commands like "end call", "volume up", or "send file".
                val externalCallNow = !isBusyCallMode &&
                    audioRouter.isExternalCallActive(micRecorder.currentAudioSessionId())
                if (externalCallNow) {
                    externalCallConfirmTicks++
                    if (externalCallConfirmTicks >= 2 && !inSilentUserCallMode) {
                        inSilentUserCallMode = true
                        pcmPlayer.setMuted(true)
                        logEvent("CALL_SILENT_ACCESS: VoIP/SIM call active -> muted playback, tools stay live")
                    }
                } else {
                    if (inSilentUserCallMode && !forceSilentUserCallMode) {
                        inSilentUserCallMode = false
                        pcmPlayer.setMuted(quietPaused)
                        logEvent("CALL_ENDED: restored voice playback seamlessly")
                    }
                    externalCallConfirmTicks = 0
                }

                val waitingSince = awaitingResponseSinceMs
                if (!inSilentUserCallMode &&
                    setupCompleted &&
                    !toolRunning.get() &&
                    !pcmPlayer.isPlaying() &&
                    waitingSince > 0L &&
                    now - waitingSince >= TURN_RESPONSE_TIMEOUT_MS
                ) {
                    logEvent("TIMEOUT_RESET: no response ${TURN_RESPONSE_TIMEOUT_MS}ms after VAD_END -> reconnecting")
                    awaitingResponseSinceMs = 0L
                    reconnectQuietly()
                }
            }
        }
    }

    private fun stopInternal(notify: Boolean) {
        if (!active.getAndSet(false)) return
        com.jarvis.assistant.service.JarvisNotificationService.onIncomingMessage = null
        silenceWatchJob?.cancel()
        silenceWatchJob = null
        healthWatchJob?.cancel()
        healthWatchJob = null
        wakeAckJob?.cancel()
        wakeAckJob = null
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
        // Hard audio-layer Owner-Only Voice Lock gate (fail-closed when Voice Lock is enrolled).
        val ownerPrint = if (!bypassVoiceLock && prefs.isVoiceLockEnabled()) prefs.getVoiceprint() else null
        if (ownerPrint != null) {
            liveVoiceRing.append(pcm, pcm.size)
            val now = SystemClock.elapsedRealtime()
            val voiced = hasSpeechEnergy(pcm)
            if (voiced && now >= ownerVerifiedUntilMs && now - lastVoiceCheckMs >= 450L) {
                lastVoiceCheckMs = now
                val allowed = runCatching {
                    speakerVerifier.isOwner(liveVoiceRing.snapshot(), ownerPrint)
                }.getOrDefault(false) // Fail-closed on error/ambiguity
                lastVoiceAllowed = allowed
                if (allowed) {
                    ownerVerifiedUntilMs = now + OWNER_GRACE_WINDOW_MS
                } else {
                    logEvent("SILENT_IGNORE: non-owner voice dropped at audio gate")
                }
            }
            if (voiced && !lastVoiceAllowed && now >= ownerVerifiedUntilMs) {
                // Drop non-owner audio silently before it reaches Gemini Live (zero reply, zero tool call).
                val silent = if (pcm.size == SILENT_PCM_CHUNK.size) SILENT_PCM_CHUNK else ByteArray(pcm.size)
                client?.sendAudioChunk(silent)
                return
            }
        }

        // While Jarvis is speaking on the built-in loudspeaker, gate speaker echo with silent
        // comfort frames unless the user clearly barges in.
        val outgoing: ByteArray = if (isLoudspeakerEchoWindow()) {
            if (lastMicLevel >= BARGE_IN_LEVEL_THRESHOLD) {
                bargeInFrames++
            } else {
                bargeInFrames = 0
            }
            if (bargeInFrames >= BARGE_IN_MIN_FRAMES) {
                pcm
            } else {
                if (pcm.size == SILENT_PCM_CHUNK.size) SILENT_PCM_CHUNK else ByteArray(pcm.size)
            }
        } else {
            bargeInFrames = 0
            pcm
        }
        val sent = client?.sendAudioChunk(outgoing) ?: false
        if (sent) {
            consecutiveSendFailures = 0
        } else if (setupCompleted) {
            consecutiveSendFailures++
            if (consecutiveSendFailures >= MAX_SEND_FAILURES) {
                consecutiveSendFailures = 0
                logEvent("RECONNECT: sendAudioChunk failed $MAX_SEND_FAILURES times (dead socket)")
                reconnectQuietly()
            }
        }
    }

    private fun isForegroundAppAGame(): Boolean {
        val pkg = runCatching {
            com.jarvis.assistant.service.JarvisAccessibilityService.instance
                ?.rootInActiveWindow
                ?.packageName
                ?.toString()
        }.getOrNull().orEmpty()
        if (pkg.isBlank() || pkg == context.packageName) return false

        val appInfo = runCatching {
            context.packageManager.getApplicationInfo(pkg, 0)
        }.getOrNull()
        if (appInfo != null) {
            if (appInfo.category == android.content.pm.ApplicationInfo.CATEGORY_GAME) return true
            @Suppress("DEPRECATION")
            if ((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_IS_GAME) != 0) return true
        }
        val lower = pkg.lowercase()
        val gameHints = listOf(
            "pubg", "freefire", "garena", "tencent.ig", "bgmi", "codm", "activision.callofduty",
            "mobilelegends", "roblox", "minecraft", "supercell", "clash", "brawl",
            "efootball", "fifa", "pes", "genshin", "mihoyo", "hoyoverse", "ludo", "subway",
            "gameloft", "asphalt", "ea.game", "konami", "epicgames", "unity3d"
        )
        return gameHints.any { lower.contains(it) }
    }

    private fun isLoudspeakerEchoWindow(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        if (isBusyCallMode || audioRouter.hasExternalOutputHeadset()) return false
        return pcmPlayer.isPlaying() || (lastTtsEndMs > 0L && nowMs - lastTtsEndMs < ECHO_TAIL_MS)
    }

    private fun hasSpeechEnergy(pcm: ByteArray): Boolean {
        val samples = pcm.size / 2
        if (samples <= 0) return false
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = kotlin.math.sqrt(sumSq / samples).toFloat()
        return (rms * 3.8f) > SPEECH_ACTIVITY_THRESHOLD
    }

    private fun logEvent(msg: String) {
        Log.i("JarvisVoice", "[${SystemClock.elapsedRealtime()}] $msg")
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
        private const val BARGE_IN_LEVEL_THRESHOLD = 0.12f
        private const val BARGE_IN_MIN_FRAMES = 1
        private const val ECHO_TAIL_MS = 80L
        private val SILENT_PCM_CHUNK = ByteArray(MicRecorder.CHUNK_BYTES)
        private const val OWNER_GRACE_WINDOW_MS = 12_000L
        private const val VERIFY_MIN_BYTES = 16_000 * 2 * 9 / 20 // ~0.45 s of 16 kHz mono PCM
        private const val MAX_PENDING_SETUP_CHUNKS = 150 // ~3.0 s of 20 ms chunks
        private const val VAD_END_SILENCE_MS = 900L
        private const val EXTENDED_SILENCE_LOG_MS = Long.MAX_VALUE
        private const val TURN_RESPONSE_TIMEOUT_MS = 28_000L
        private const val MAX_SEND_FAILURES = 10
    }
}
