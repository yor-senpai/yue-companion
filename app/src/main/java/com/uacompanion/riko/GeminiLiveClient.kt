package com.uacompanion.riko

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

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
        fun onError(message: String)
        fun onClosed(reason: String)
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

    val isReady: Boolean
        get() = activeSocket != null && isSetupDone

    val isConnectingNow: Boolean
        get() = activeSocket != null && isConnectingFlag && !isSetupDone

    fun connect(apiKey: String, model: String, voice: String, systemPrompt: String) {
        disconnect()
        isSetupDone = false
        isConnectingFlag = true
        currentModel = model
        lastWsStatus = "Connecting ($model)…"

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildEndpointUrl(apiKey))
            .build()

        lateinit var createdSocket: WebSocket
        createdSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket) return
                lastWsStatus = "Socket open, sending setup…"
                val setupPayload = GeminiLiveProtocol.buildSetupJson(model, voice, systemPrompt)
                webSocket.send(setupPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket) return
                handleJsonMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== activeSocket) return
                handleJsonMessage(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                val msg = reason.ifBlank { "Closing ($code)" }
                lastWsStatus = "Server closing ($code): $msg"
                if (code != 1000) {
                    listener.onError("WebSocket closed ($code): $msg")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                activeSocket = null
                val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                val msg = "${t.message ?: "Connection failed"}$codeInfo"
                lastWsStatus = "Failure: $msg"
                listener.onError(msg)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // Ignore late callbacks from previously replaced/closed sockets!
                if (webSocket !== activeSocket) return
                isSetupDone = false
                isConnectingFlag = false
                activeSocket = null
                val msg = reason.ifBlank { "Closed ($code)" }
                lastWsStatus = "Closed ($code): $msg"
                if (code != 1000 && code != 1001) {
                    listener.onError("WebSocket closed ($code): $msg")
                } else {
                    listener.onClosed(msg)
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
                        listener.onError(event.message)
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

    fun sendAudioChunk(pcm16kBytes: ByteArray, length: Int) {
        val sock = activeSocket ?: return
        if (!isSetupDone || length <= 0) return
        sock.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16kBytes, length, currentModel))
    }

    fun sendAudioStreamEnd() {
        val sock = activeSocket ?: return
        if (!isSetupDone) return
        sock.send(GeminiLiveProtocol.buildAudioStreamEndJson())
    }

    fun sendTextMessage(text: String) {
        val sock = activeSocket ?: return
        if (!isSetupDone || text.isBlank()) return
        sock.send(GeminiLiveProtocol.buildTextTurnJson(text.trim()))
    }

    fun sendToolResponse(callId: String, name: String, resultMessage: String) {
        val sock = activeSocket ?: return
        sock.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultMessage))
    }

    fun disconnect() {
        isSetupDone = false
        isConnectingFlag = false
        val old = activeSocket
        activeSocket = null
        lastWsStatus = "Disconnected"
        old?.close(1000, "Client closed")
    }
}
