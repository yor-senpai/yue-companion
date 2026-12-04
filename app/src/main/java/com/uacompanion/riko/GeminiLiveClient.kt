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
    private var webSocket: WebSocket? = null

    @Volatile
    private var isSetupDone = false

    val isReady: Boolean
        get() = webSocket != null && isSetupDone

    fun connect(apiKey: String, model: String, voice: String, systemPrompt: String) {
        disconnect()
        isSetupDone = false

        val request = Request.Builder()
            .url(GeminiLiveProtocol.buildEndpointUrl(apiKey))
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setupPayload = GeminiLiveProtocol.buildSetupJson(model, voice, systemPrompt)
                webSocket.send(setupPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleJsonMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleJsonMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isSetupDone = false
                val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                listener.onError("${t.message ?: "Connection failed"}$codeInfo")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isSetupDone = false
                listener.onClosed(reason.ifBlank { "Closed ($code)" })
            }
        })
    }

    private fun handleJsonMessage(rawJson: String) {
        try {
            val events = GeminiLiveProtocol.parseServerMessage(rawJson)
            for (event in events) {
                when (event) {
                    is LiveServerEvent.SetupComplete -> {
                        isSetupDone = true
                        listener.onConnected()
                    }
                    is LiveServerEvent.AudioChunk ->
                        listener.onAudioReceived(event.pcmBytes, event.sampleRateHz)
                    is LiveServerEvent.InputTranscript -> listener.onInputTranscript(event.text)
                    is LiveServerEvent.OutputTranscript -> listener.onOutputTranscript(event.text)
                    is LiveServerEvent.ModelText -> listener.onOutputTranscript(event.text)
                    is LiveServerEvent.ToolCall ->
                        listener.onToolCall(event.callId, event.name, event.args)
                    is LiveServerEvent.Interrupted -> listener.onInterrupted()
                    is LiveServerEvent.TurnComplete -> listener.onTurnComplete()
                }
            }
        } catch (e: Exception) {
            listener.onError("Parse error: ${e.message}")
        }
    }

    fun sendAudioChunk(pcm16kBytes: ByteArray, length: Int) {
        if (!isReady || length <= 0) return
        webSocket?.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16kBytes, length))
    }

    fun sendAudioStreamEnd() {
        if (!isReady) return
        webSocket?.send(GeminiLiveProtocol.buildAudioStreamEndJson())
    }

    fun sendTextMessage(text: String) {
        if (!isReady || text.isBlank()) return
        webSocket?.send(GeminiLiveProtocol.buildTextTurnJson(text.trim()))
    }

    fun sendToolResponse(callId: String, name: String, resultMessage: String) {
        if (webSocket == null) return
        webSocket?.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultMessage))
    }

    fun disconnect() {
        isSetupDone = false
        webSocket?.close(1000, "Client closed")
        webSocket = null
    }
}
