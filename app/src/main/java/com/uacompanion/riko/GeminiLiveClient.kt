package com.uacompanion.riko

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveClient(
    private val listener: Listener
) {
    interface Listener {
        fun onConnected()
        fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int)
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onInterrupted()
        fun onTurnComplete()
        fun onError(message: String, closeCode: Int = 0)
        fun onClosed(reason: String, code: Int = 1000)
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var activeSocket: WebSocket? = null

    @Volatile
    private var isSetupDone = false

    @Volatile
    private var isConnectingFlag = false

    @Volatile
    private var currentModel = ""

    @Volatile
    var lastWsStatus: String = "Idle"
        private set

    @Volatile
    var lastCloseCode: Int = 0
        private set

    private val sentFrameCount = AtomicLong(0L)
    private val recvFrameCount = AtomicLong(0L)

    val wsFramesSent: Long get() = sentFrameCount.get()
    val wsFramesReceived: Long get() = recvFrameCount.get()

    val isReady: Boolean
        get() = activeSocket != null && isSetupDone

    val isConnectingNow: Boolean
        get() = activeSocket != null && isConnectingFlag && !isSetupDone

    fun connect(
        apiKey: String,
        model: String,
        voice: String,
        systemPrompt: String,
        enableTools: Boolean = true
    ) {
        disconnect(notifyClose = false)
        isSetupDone = false
        isConnectingFlag = true
        currentModel = model
        lastCloseCode = 0
        lastWsStatus = "Connecting ($model)…"

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildEndpointUrl(apiKey))
            .build()

        lateinit var createdSocket: WebSocket
        createdSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket) return
                lastWsStatus = "Socket open, sending setup…"
                val setupPayload = GeminiLiveProtocol.buildSetupJson(
                    model = model,
                    voiceName = voice,
                    systemPrompt = systemPrompt,
                    enableMemoryTools = enableTools
                )
                if (webSocket.send(setupPayload)) {
                    sentFrameCount.incrementAndGet()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket) return
                recvFrameCount.incrementAndGet()
                handleJsonMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== activeSocket) return
                recvFrameCount.incrementAndGet()
                handleJsonMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                lastCloseCode = code
                val msg = reason.ifBlank { "Closing ($code)" }
                lastWsStatus = "Server closing ($code): $msg"
                if (code != 1000) {
                    listener.onError("WebSocket closed ($code): $msg", code)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                activeSocket = null
                val httpCode = response?.code ?: 0
                lastCloseCode = httpCode
                val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                val msg = "${t.message ?: "Connection failed"}$codeInfo"
                lastWsStatus = "Failure: $msg"
                listener.onError(msg, httpCode)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                activeSocket = null
                lastCloseCode = code
                val msg = reason.ifBlank { "Closed ($code)" }
                lastWsStatus = "Closed ($code): $msg"
                if (code != 1000 && code != 1001) {
                    listener.onError("WebSocket closed ($code): $msg", code)
                } else {
                    listener.onClosed(msg, code)
                }
            }
        })
        activeSocket = createdSocket
    }

    private fun handleJsonMessage(rawJson: String) {
        try {
            val events = GeminiLiveProtocol.parseServerMessage(rawJson)
            for (event in events) {
                when (event) {
                    is LiveServerEvent.SetupComplete -> {
                        isSetupDone = true
                        isConnectingFlag = false
                        lastWsStatus = "SetupComplete (Ready)"
                        listener.onConnected()
                    }
                    is LiveServerEvent.AudioChunk ->
                        listener.onAudioReceived(event.pcmBytes, event.sampleRateHz)
                    is LiveServerEvent.InputTranscript -> listener.onInputTranscript(event.text)
                    is LiveServerEvent.OutputTranscript -> listener.onOutputTranscript(event.text)
                    is LiveServerEvent.ModelText -> listener.onOutputTranscript(event.text)
                    is LiveServerEvent.ToolCall ->
                        listener.onToolCall(event.callId, event.name, event.args)
                    is LiveServerEvent.ServerError -> {
                        lastWsStatus = "ServerError: ${event.message}"
                        listener.onError(event.message, 1007)
                    }
                    is LiveServerEvent.Interrupted -> listener.onInterrupted()
                    is LiveServerEvent.TurnComplete -> listener.onTurnComplete()
                }
            }
        } catch (e: Exception) {
            lastWsStatus = "Parse error: ${e.message}"
            listener.onError("Parse error: ${e.message}")
        }
    }

    fun sendAudioChunk(pcm16kBytes: ByteArray, length: Int): Boolean {
        val sock = activeSocket ?: return false
        if (!isSetupDone || length <= 0) return false
        val ok = sock.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16kBytes, length, currentModel))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendAudioStreamEnd(): Boolean {
        val sock = activeSocket ?: return false
        if (!isSetupDone) return false
        val ok = sock.send(GeminiLiveProtocol.buildAudioStreamEndJson())
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendTextMessage(text: String): Boolean {
        val sock = activeSocket ?: return false
        if (!isSetupDone || text.isBlank()) return false
        val ok = sock.send(GeminiLiveProtocol.buildTextTurnJson(text.trim()))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendToolResponse(callId: String, name: String, resultMessage: String): Boolean {
        val sock = activeSocket ?: return false
        val ok = sock.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultMessage))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun disconnect(notifyClose: Boolean = false) {
        isSetupDone = false
        isConnectingFlag = false
        val old = activeSocket
        activeSocket = null
        lastWsStatus = "Disconnected"
        old?.close(1000, "Client closed")
        if (notifyClose) {
            listener.onClosed("Client closed", 1000)
        }
    }
}
