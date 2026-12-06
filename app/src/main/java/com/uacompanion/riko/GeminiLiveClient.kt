package com.uacompanion.riko

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Authoritative Gemini Live WebSocket client preserving the Version 1 BidiGenerateContent
 * protocol with strict single-socket ownership, generation gating to block stale callbacks,
 * and guaranteed single-terminal error/close delivery (never firing onClosing + onClosed twice).
 */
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

    private val socketLock = Any()
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var activeGeneration = 0L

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
        get() = synchronized(socketLock) { activeSocket != null && isSetupDone }

    val isConnectingNow: Boolean
        get() = synchronized(socketLock) { activeSocket != null && isConnectingFlag && !isSetupDone }

    fun connect(
        apiKey: String,
        model: String,
        voice: String,
        systemPrompt: String,
        enableTools: Boolean = true
    ) {
        val myGeneration: Long
        synchronized(socketLock) {
            closeCurrentSocketLocked()
            myGeneration = generationCounter.incrementAndGet()
            activeGeneration = myGeneration
            isSetupDone = false
            isConnectingFlag = true
            currentModel = model
            lastCloseCode = 0
            lastWsStatus = "Connecting ($model)…"

            val request = Request.Builder()
                .url(GeminiLiveProtocol.buildEndpointUrl(apiKey))
                .build()

            val terminalNotified = AtomicBoolean(false)
            val createdSocket = client.newWebSocket(request, object : WebSocketListener() {
                private fun isStale(webSocket: WebSocket): Boolean {
                    return activeGeneration != myGeneration || activeSocket !== webSocket
                }

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(socketLock) {
                        if (isStale(webSocket)) return
                        lastWsStatus = "Socket open, sending setup…"
                    }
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
                    if (isStale(webSocket)) return
                    recvFrameCount.incrementAndGet()
                    handleJsonMessage(myGeneration, webSocket, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (isStale(webSocket)) return
                    recvFrameCount.incrementAndGet()
                    handleJsonMessage(myGeneration, webSocket, bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    synchronized(socketLock) {
                        if (isStale(webSocket)) return
                        isSetupDone = false
                        isConnectingFlag = false
                        lastCloseCode = code
                        val msg = reason.ifBlank { "Closing ($code)" }
                        lastWsStatus = "Server closing ($code): $msg"
                    }
                    try {
                        webSocket.close(1000, null)
                    } catch (_: Exception) {
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val codeInfo: Int
                    val msg: String
                    synchronized(socketLock) {
                        if (isStale(webSocket)) return
                        isSetupDone = false
                        isConnectingFlag = false
                        activeSocket = null
                        codeInfo = response?.code ?: 0
                        lastCloseCode = codeInfo
                        val suffix = response?.code?.let { " (HTTP $it)" } ?: ""
                        msg = "${t.message ?: "Connection failed"}$suffix"
                        lastWsStatus = "Failure: $msg"
                    }
                    if (terminalNotified.compareAndSet(false, true)) {
                        listener.onError(msg, codeInfo)
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    val msg: String
                    synchronized(socketLock) {
                        if (isStale(webSocket)) return
                        isSetupDone = false
                        isConnectingFlag = false
                        activeSocket = null
                        lastCloseCode = code
                        msg = reason.ifBlank { "Closed ($code)" }
                        lastWsStatus = "Closed ($code): $msg"
                    }
                    if (terminalNotified.compareAndSet(false, true)) {
                        if (code != 1000 && code != 1001) {
                            listener.onError("WebSocket closed ($code): $msg", code)
                        } else {
                            listener.onClosed(msg, code)
                        }
                    }
                }
            })
            activeSocket = createdSocket
        }
    }

    private fun handleJsonMessage(expectedGen: Long, socket: WebSocket, rawJson: String) {
        try {
            val events = GeminiLiveProtocol.parseServerMessage(rawJson)
            for (event in events) {
                if (activeGeneration != expectedGen || activeSocket !== socket) return
                when (event) {
                    is LiveServerEvent.SetupComplete -> {
                        synchronized(socketLock) {
                            if (activeGeneration != expectedGen || activeSocket !== socket) return
                            isSetupDone = true
                            isConnectingFlag = false
                            lastWsStatus = "SetupComplete (Ready)"
                        }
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
                        synchronized(socketLock) {
                            lastWsStatus = "ServerError: ${event.message}"
                        }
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
        val sock: WebSocket
        val modelSnap: String
        synchronized(socketLock) {
            sock = activeSocket ?: return false
            if (!isSetupDone || length <= 0) return false
            modelSnap = currentModel
        }
        val ok = sock.send(GeminiLiveProtocol.buildAudioChunkJson(pcm16kBytes, length, modelSnap))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendAudioStreamEnd(): Boolean {
        val sock: WebSocket
        synchronized(socketLock) {
            sock = activeSocket ?: return false
            if (!isSetupDone) return false
        }
        val ok = sock.send(GeminiLiveProtocol.buildAudioStreamEndJson())
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendTextMessage(text: String): Boolean {
        val sock: WebSocket
        synchronized(socketLock) {
            sock = activeSocket ?: return false
            if (!isSetupDone || text.isBlank()) return false
        }
        val ok = sock.send(GeminiLiveProtocol.buildTextTurnJson(text.trim()))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun sendToolResponse(callId: String, name: String, resultMessage: String): Boolean {
        val sock: WebSocket
        synchronized(socketLock) {
            sock = activeSocket ?: return false
            if (!isSetupDone) return false
        }
        val ok = sock.send(GeminiLiveProtocol.buildToolResponseJson(callId, name, resultMessage))
        if (ok) sentFrameCount.incrementAndGet()
        return ok
    }

    fun disconnect(notifyClose: Boolean = false) {
        synchronized(socketLock) {
            generationCounter.incrementAndGet()
            activeGeneration = generationCounter.get()
            closeCurrentSocketLocked()
            lastWsStatus = "Disconnected"
        }
        if (notifyClose) {
            listener.onClosed("Client closed", 1000)
        }
    }

    private fun closeCurrentSocketLocked() {
        isSetupDone = false
        isConnectingFlag = false
        val old = activeSocket
        activeSocket = null
        try {
            old?.close(1000, "Client closed")
        } catch (_: Exception) {
        }
    }
}
