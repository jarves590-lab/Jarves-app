package com.jarvis.assistant.live

import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jarvis.assistant.data.JarvisConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency OkHttp WebSocket client for the Gemini Live BidiGenerateContent API.
 */
class GeminiLiveClient(
    private val okHttpClient: OkHttpClient = defaultClient()
) {

    data class FunctionCallItem(val id: String, val name: String, val args: JsonObject)

    interface Listener {
        fun onSetupComplete()
        fun onAudioChunk(pcmBytes: ByteArray)
        fun onInterrupted()
        fun onTurnComplete()
        fun onInputTranscription(text: String)
        fun onToolCalls(calls: List<FunctionCallItem>)
        fun onGoAway()
        fun onSessionResumptionHandle(handle: String) {}
        fun onClosed(code: Int, reason: String)
        fun onFailure(errorSummary: String, isTransient: Boolean)
    }

    private val gson = Gson()
    @Volatile
    private var webSocket: WebSocket? = null
    private var ioScope: CoroutineScope? = null
    private var sendChannel: Channel<String>? = null
    private var receiveChannel: Channel<String>? = null
    private val lastSendHealthy = AtomicBoolean(true)

    fun connect(
        apiKey: String,
        voiceName: String,
        systemInstruction: String,
        includeTools: Boolean,
        resumptionHandle: String? = null,
        modelName: String = JarvisConstants.GEMINI_MODEL,
        includeGoogleSearch: Boolean = true,
        includeSessionFeatures: Boolean = true,
        listener: Listener
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val outCh = Channel<String>(capacity = 96, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val inCh = Channel<String>(capacity = 128, onBufferOverflow = BufferOverflow.SUSPEND)
        ioScope = scope
        sendChannel = outCh
        receiveChannel = inCh
        lastSendHealthy.set(true)

        // Dedicated send coroutine so urgent audio thread never blocks on OkHttp socket locks.
        scope.launch(Dispatchers.IO) {
            for (payload in outCh) {
                val ws = webSocket
                val ok = if (ws != null) runCatching { ws.send(payload) }.getOrDefault(false) else false
                lastSendHealthy.set(ok)
            }
        }

        // Dedicated receive coroutine so OkHttp reader never stalls on JSON parse or Base64 decode.
        scope.launch(Dispatchers.Default) {
            for (raw in inCh) {
                handleJsonMessage(raw, listener)
            }
        }

        val url = "${JarvisConstants.GEMINI_WS_ENDPOINT}?key=$apiKey"
        val request = Request.Builder().url(url).build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setupPayload = buildSetupPayload(
                    voiceName,
                    systemInstruction,
                    includeTools,
                    resumptionHandle,
                    modelName,
                    includeGoogleSearch,
                    includeSessionFeatures
                )
                ws.send(gson.toJson(setupPayload))
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (inCh.trySend(text).isFailure) {
                    handleJsonMessage(text, listener)
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                // Gemini Live sends UTF-8 JSON inside binary WebSocket frames.
                val utf8 = bytes.utf8()
                if (inCh.trySend(utf8).isFailure) {
                    handleJsonMessage(utf8, listener)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                lastSendHealthy.set(false)
                ws.close(code, reason)
                listener.onClosed(code, reason)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                lastSendHealthy.set(false)
                listener.onClosed(code, reason)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                lastSendHealthy.set(false)
                val httpCode = response?.code
                val throwableMsg = t.message
                val msg = when {
                    httpCode != null -> "http $httpCode"
                    !throwableMsg.isNullOrBlank() -> throwableMsg.take(32).lowercase()
                    else -> "socket failed"
                }
                val isTransient = httpCode == null || httpCode >= 500 || httpCode == 429
                listener.onFailure(msg, isTransient)
            }
        })
    }

    fun sendAudioChunk(pcmBytes: ByteArray): Boolean {
        val ws = webSocket ?: return false
        val ch = sendChannel
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val audio = JsonObject().apply {
            addProperty("mimeType", "audio/pcm;rate=16000")
            addProperty("data", b64)
        }
        val realtimeInput = JsonObject().apply {
            add("audio", audio)
        }
        val root = JsonObject().apply {
            add("realtimeInput", realtimeInput)
        }
        val json = gson.toJson(root)
        return if (ch != null) {
            ch.trySend(json).isSuccess && lastSendHealthy.get()
        } else {
            runCatching { ws.send(json) }.getOrDefault(false)
        }
    }

    /**
     * Streams a JPEG screenshot frame directly into Gemini Live so Jarvis can visually see the screen.
     */
    fun sendImageFrame(jpegBase64: String) {
        val mediaObj = JsonObject().apply {
            addProperty("mimeType", "image/jpeg")
            addProperty("data", jpegBase64)
        }
        val realtimeInput = JsonObject().apply {
            add("video", mediaObj)
        }
        val root = JsonObject().apply {
            add("realtimeInput", realtimeInput)
        }
        val json = gson.toJson(root)
        val ch = sendChannel
        if (ch == null || ch.trySend(json).isFailure) {
            webSocket?.send(json)
        }
    }

    fun sendClientUserText(text: String) {
        val part = JsonObject().apply { addProperty("text", text) }
        val parts = JsonArray().apply { add(part) }
        val turn = JsonObject().apply {
            addProperty("role", "user")
            add("parts", parts)
        }
        val turns = JsonArray().apply { add(turn) }
        val clientContent = JsonObject().apply {
            add("turns", turns)
            addProperty("turnComplete", true)
        }
        val root = JsonObject().apply {
            add("clientContent", clientContent)
        }
        webSocket?.send(gson.toJson(root))
    }

    fun sendToolResponses(responses: List<Pair<FunctionCallItem, JsonObject>>) {
        val list = JsonArray()
        for ((call, resultObj) in responses) {
            val item = JsonObject().apply {
                if (call.id.isNotEmpty()) addProperty("id", call.id)
                addProperty("name", call.name)
                add("response", JsonObject().apply { add("result", resultObj) })
            }
            list.add(item)
        }
        val toolResponse = JsonObject().apply {
            add("functionResponses", list)
        }
        val root = JsonObject().apply {
            add("toolResponse", toolResponse)
        }
        webSocket?.send(gson.toJson(root))
    }

    fun close(code: Int = 1000, reason: String = "done") {
        lastSendHealthy.set(false)
        runCatching { sendChannel?.close() }
        sendChannel = null
        runCatching { receiveChannel?.close() }
        receiveChannel = null
        runCatching { ioScope?.cancel() }
        ioScope = null
        val ws = webSocket
        webSocket = null
        ws?.close(code, reason)
    }

    private fun handleJsonMessage(raw: String, listener: Listener) {
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return

        if (root.has("setupComplete")) {
            listener.onSetupComplete()
        }

        if (root.has("goAway")) {
            listener.onGoAway()
        }

        if (root.has("sessionResumptionUpdate")) {
            val update = root.getAsJsonObject("sessionResumptionUpdate")
            val resumable = update.get("resumable")?.asBoolean ?: false
            val newHandle = update.get("newHandle")?.asString.orEmpty()
            if (resumable && newHandle.isNotBlank()) {
                listener.onSessionResumptionHandle(newHandle)
            }
        }

        if (root.has("toolCall")) {
            val calls = parseToolCalls(root.getAsJsonObject("toolCall"))
            if (calls.isNotEmpty()) {
                listener.onToolCalls(calls)
            }
        }

        if (root.has("serverContent")) {
            val sc = root.getAsJsonObject("serverContent")
            if (sc.has("interrupted") && sc.get("interrupted").asBoolean) {
                listener.onInterrupted()
            }
            if (sc.has("inputTranscription")) {
                val txt = sc.getAsJsonObject("inputTranscription").get("text")?.asString.orEmpty()
                if (txt.isNotBlank()) {
                    listener.onInputTranscription(txt)
                }
            }
            if (sc.has("modelTurn")) {
                val modelTurn = sc.getAsJsonObject("modelTurn")
                val parts = modelTurn.getAsJsonArray("parts")
                if (parts != null) {
                    for (el in parts) {
                        val partObj = el.asJsonObject
                        if (partObj.has("inlineData")) {
                            val inline = partObj.getAsJsonObject("inlineData")
                            val mime = inline.get("mimeType")?.asString.orEmpty()
                            val data = inline.get("data")?.asString.orEmpty()
                            if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                                val decoded = Base64.decode(data, Base64.DEFAULT)
                                listener.onAudioChunk(decoded)
                            }
                        }
                    }
                }
            }
            if (sc.has("turnComplete") && sc.get("turnComplete").asBoolean) {
                listener.onTurnComplete()
            }
        }
    }

    private fun parseToolCalls(toolCall: JsonObject): List<FunctionCallItem> {
        val arr = toolCall.getAsJsonArray("functionCalls") ?: return emptyList()
        val result = ArrayList<FunctionCallItem>(arr.size())
        for (el in arr) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.asString.orEmpty()
            val name = obj.get("name")?.asString.orEmpty()
            val args = obj.getAsJsonObject("args") ?: JsonObject()
            if (name.isNotEmpty()) {
                result.add(FunctionCallItem(id, name, args))
            }
        }
        return result
    }

    private fun buildSetupPayload(
        voiceName: String,
        systemInstructionText: String,
        includeTools: Boolean,
        resumptionHandle: String? = null,
        modelName: String = JarvisConstants.GEMINI_MODEL,
        includeGoogleSearch: Boolean = true,
        includeSessionFeatures: Boolean = true
    ): JsonObject {
        val prebuilt = JsonObject().apply { addProperty("voiceName", voiceName) }
        val voiceConfig = JsonObject().apply { add("prebuiltVoiceConfig", prebuilt) }
        val speechConfig = JsonObject().apply { add("voiceConfig", voiceConfig) }
        val modalities = JsonArray().apply { add("AUDIO") }
        val generationConfig = JsonObject().apply {
            add("responseModalities", modalities)
            add("speechConfig", speechConfig)
        }

        val setup = JsonObject().apply {
            addProperty("model", modelName.ifBlank { JarvisConstants.GEMINI_MODEL })
            add("generationConfig", generationConfig)
            if (systemInstructionText.isNotBlank()) {
                val sysParts = JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", systemInstructionText) })
                }
                add("systemInstruction", JsonObject().apply { add("parts", sysParts) })
            }
            if (includeSessionFeatures) {
                // Enable sliding-window compression so sessions never expire after 15 minutes (unlimited live calls).
                add("contextWindowCompression", JsonObject().apply {
                    add("slidingWindow", JsonObject())
                })
                // Enable session resumption so server-side ~10 min WebSocket rotations keep full conversation context.
                val resumption = JsonObject().apply {
                    if (!resumptionHandle.isNullOrBlank()) {
                        addProperty("handle", resumptionHandle)
                    }
                }
                add("sessionResumption", resumption)
            }
            val vad = JsonObject().apply {
                addProperty("disabled", false)
                addProperty("silenceDurationMs", 450)
            }
            add("realtimeInputConfig", JsonObject().apply {
                add("automaticActivityDetection", vad)
            })
            add("inputAudioTranscription", JsonObject())
            if (includeTools) {
                val toolsArr = JsonArray().apply {
                    add(JsonObject().apply {
                        add("functionDeclarations", ToolDeclarations.buildFunctionDeclarations())
                    })
                    if (includeGoogleSearch) {
                        // Enable real-time Google Search grounding when supported by the model.
                        add(JsonObject().apply {
                            add("googleSearch", JsonObject())
                        })
                    }
                }
                add("tools", toolsArr)
            }
        }

        return JsonObject().apply { add("setup", setup) }
    }

    companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        suspend fun testConnection(apiKey: String): Boolean {
            val trimmed = apiKey.trim()
            if (trimmed.isEmpty()) return false
            val result = CompletableDeferred<Boolean>()
            val client = GeminiLiveClient()
            client.connect(
                apiKey = trimmed,
                voiceName = JarvisConstants.DEFAULT_VOICE,
                systemInstruction = "",
                includeTools = false,
                listener = object : Listener {
                    override fun onSetupComplete() {
                        result.complete(true)
                    }
                    override fun onAudioChunk(pcmBytes: ByteArray) {}
                    override fun onInterrupted() {}
                    override fun onTurnComplete() {}
                    override fun onInputTranscription(text: String) {}
                    override fun onToolCalls(calls: List<FunctionCallItem>) {}
                    override fun onGoAway() {}
                    override fun onClosed(code: Int, reason: String) {
                        result.complete(false)
                    }
                    override fun onFailure(errorSummary: String, isTransient: Boolean) {
                        result.complete(false)
                    }
                }
            )
            val ok = withTimeoutOrNull(9_000L) { result.await() } ?: false
            client.close()
            return ok
        }
    }
}
