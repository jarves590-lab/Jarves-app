package com.jarvis.assistant.live

import android.content.Context
import com.jarvis.assistant.audio.AudioSessionRouter
import com.jarvis.assistant.audio.PcmPlayer
import com.jarvis.assistant.data.JarvisPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Previews a chosen voice by opening a short Gemini Live session and streaming a single sample line.
 */
class VoicePreviewPlayer(
    private val context: Context,
    private val prefs: JarvisPreferences
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentClient: GeminiLiveClient? = null
    private var currentPlayer: PcmPlayer? = null
    private var currentRouter: AudioSessionRouter? = null
    private var timeoutJob: Job? = null

    fun playPreview(
        voiceName: String,
        onState: (playingVoice: String?) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        prefs.setVoice(voiceName)

        val apiKey = prefs.getApiKey()
        if (apiKey.isNullOrBlank()) {
            onError("add your api key in settings")
            onState(null)
            return
        }

        onState(voiceName)
        val router = AudioSessionRouter(context).also { it.acquire() }
        val player = PcmPlayer(onLevel = {}, onPlaybackStateChanged = {}).also { it.start() }
        val client = GeminiLiveClient()

        currentRouter = router
        currentPlayer = player
        currentClient = client

        timeoutJob = scope.launch {
            delay(12_000L)
            stop()
            onState(null)
        }

        client.connect(
            apiKey = apiKey,
            voiceName = voiceName,
            systemInstruction = "You are Jarvis. Speak concisely and naturally.",
            includeTools = false,
            listener = object : GeminiLiveClient.Listener {
                override fun onSetupComplete() {
                    client.sendClientUserText("Say only: Hi, this is my new voice.")
                }

                override fun onAudioChunk(pcmBytes: ByteArray) {
                    player.enqueue(pcmBytes)
                }

                override fun onInterrupted() {
                    player.interrupt()
                }

                override fun onTurnComplete() {
                    scope.launch {
                        player.awaitDrain(6_000L)
                        stop()
                        onState(null)
                    }
                }

                override fun onInputTranscription(text: String) {}
                override fun onToolCalls(calls: List<GeminiLiveClient.FunctionCallItem>) {}
                override fun onGoAway() {}

                override fun onClosed(code: Int, reason: String) {
                    stop()
                    onState(null)
                }

                override fun onFailure(errorSummary: String, isTransient: Boolean) {
                    stop()
                    onError(errorSummary)
                    onState(null)
                }
            }
        )
    }

    fun stop() {
        timeoutJob?.cancel()
        timeoutJob = null
        runCatching { currentClient?.close(1000, "preview_done") }
        currentClient = null
        runCatching { currentPlayer?.stop() }
        currentPlayer = null
        runCatching { currentRouter?.release() }
        currentRouter = null
    }
}
