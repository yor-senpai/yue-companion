package com.uacompanion.riko

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    LISTENING,
    PROCESSING,
    SPEAKING,
    RECONNECTING,
    ERROR
}

/**
 * Centralized Voice Session Manager restoring Version 1 Gemini Live WebSocket pipeline
 * with a strict state machine, single microphone owner, off-thread tool execution, and
 * bounded non-looping reconnect protection.
 */
class VoiceSessionManager(
    private val prefs: Prefs,
    private val buildSystemPrompt: () -> String,
    private val executeToolAsync: (callId: String, name: String, args: JSONObject) -> String,
    private val callback: Callback
) : GeminiLiveClient.Listener {

    interface Callback {
        fun onStateChanged(state: VoiceSessionState, statusMessage: String?)
        fun onVoiceLevel(level: Float, isSpeaking: Boolean)
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onTurnComplete()
        fun onInterrupted()
        fun onSessionError(message: String)
    }

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toolExecutor = Executors.newSingleThreadExecutor()

    private val liveClient = GeminiLiveClient(this)
    private val audioEngine = AudioEngine(
        onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
        onMouthLevel = { level -> callback.onVoiceLevel(level, true) },
        onSpeakingChanged = { speaking ->
            handleSpeakingChanged(speaking)
        },
        onMicLevel = { level ->
            if (currentState == VoiceSessionState.LISTENING) {
                callback.onVoiceLevel(level, false)
            }
        },
        onMicError = { err ->
            synchronized(stateLock) {
                if (wantMicActive) {
                    wantMicActive = false
                    lastErrorMessage = err
                    setStateLocked(VoiceSessionState.ERROR, err)
                }
            }
            callback.onSessionError(err)
        }
    )

    private val stateRef = AtomicReference(VoiceSessionState.IDLE)
    val currentState: VoiceSessionState get() = stateRef.get()

    @Volatile
    private var wantMicActive = false

    @Volatile
    private var userCancelled = false

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var lastErrorMessage: String? = null

    @Volatile
    private var pendingTextQueue = ArrayDeque<String>()

    @Volatile
    private var pendingReconnectRunnable: Runnable? = null

    fun isMicStreaming(): Boolean = wantMicActive && audioEngine.getDiagnostics().isRecording

    fun isWebSocketReady(): Boolean = liveClient.isReady

    fun getLastWsStatus(): String = liveClient.lastWsStatus

    fun getWsCounters(): Pair<Long, Long> = liveClient.wsFramesSent to liveClient.wsFramesReceived

    fun getAudioDiagnostics(): AudioDiagnostics = audioEngine.getDiagnostics()

    fun toggleHandsFreeMic(): Boolean {
        if (prefs.apiKey.isBlank()) {
            setState(VoiceSessionState.ERROR, "Gemini API Key missing")
            callback.onSessionError("Gemini API Key missing. Configure it in Profile & Memory.")
            return false
        }

        synchronized(stateLock) {
            val st = currentState
            if (st == VoiceSessionState.CONNECTING || st == VoiceSessionState.RECONNECTING) {
                // Prevent duplicate listener / socket thrashing while connecting
                return true
            }

            if (!liveClient.isReady) {
                userCancelled = false
                reconnectAttempts = 0
                wantMicActive = true
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
                return true
            }

            if (wantMicActive) {
                wantMicActive = false
                audioEngine.stopRecording()
                liveClient.sendAudioStreamEnd()
                setStateLocked(
                    if (audioEngine.getDiagnostics().isPlaying) VoiceSessionState.SPEAKING
                    else VoiceSessionState.CONNECTED,
                    null
                )
            } else {
                if (audioEngine.startRecording()) {
                    wantMicActive = true
                    setStateLocked(VoiceSessionState.LISTENING, null)
                } else {
                    wantMicActive = false
                    val msg = "Unable to open device microphone"
                    setStateLocked(VoiceSessionState.ERROR, msg)
                    callback.onSessionError(msg)
                    return false
                }
            }
            return true
        }
    }

    fun startPushToTalk() {
        if (prefs.apiKey.isBlank()) {
            callback.onSessionError("Gemini API Key missing.")
            return
        }
        synchronized(stateLock) {
            val st = currentState
            if (st == VoiceSessionState.CONNECTING || st == VoiceSessionState.RECONNECTING) return
            userCancelled = false
            wantMicActive = true
            if (!liveClient.isReady) {
                reconnectAttempts = 0
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            } else if (audioEngine.startRecording()) {
                setStateLocked(VoiceSessionState.LISTENING, null)
            } else {
                wantMicActive = false
                setStateLocked(VoiceSessionState.ERROR, "Unable to open microphone")
            }
        }
    }

    fun stopPushToTalk() {
        synchronized(stateLock) {
            if (!wantMicActive) return
            wantMicActive = false
            audioEngine.stopRecording()
            if (liveClient.isReady) {
                liveClient.sendAudioStreamEnd()
                setStateLocked(VoiceSessionState.PROCESSING, null)
            } else if (!userCancelled && currentState != VoiceSessionState.ERROR) {
                setStateLocked(VoiceSessionState.CONNECTED, null)
            }
        }
    }

    fun connectOnly() {
        if (prefs.apiKey.isBlank()) return
        synchronized(stateLock) {
            if (liveClient.isReady || liveClient.isConnectingNow) return
            userCancelled = false
            reconnectAttempts = 0
            wantMicActive = false
            connectLocked(useTools = !prefs.v1MinimalVoiceMode)
        }
    }

    fun sendTextTurn(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (prefs.apiKey.isBlank()) {
            callback.onSessionError("Gemini API Key missing.")
            return false
        }
        synchronized(stateLock) {
            userCancelled = false
            if (liveClient.isReady) {
                setStateLocked(VoiceSessionState.PROCESSING, null)
                return liveClient.sendTextMessage(clean)
            }
            pendingTextQueue.addLast(clean)
            if (!liveClient.isConnectingNow) {
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            }
            return true
        }
    }

    fun sendToolResponse(callId: String, name: String, result: String) {
        liveClient.sendToolResponse(callId, name, result)
    }

    fun stopSession() {
        synchronized(stateLock) {
            userCancelled = true
            wantMicActive = false
            pendingTextQueue.clear()
            cancelPendingReconnectLocked()
            audioEngine.stopRecording()
            audioEngine.stopPlayback()
            liveClient.disconnect(notifyClose = false)
            setStateLocked(VoiceSessionState.IDLE, null)
        }
    }

    fun release() {
        stopSession()
        audioEngine.release()
        toolExecutor.shutdownNow()
    }

    private fun connectLocked(useTools: Boolean) {
        cancelPendingReconnectLocked()
        lastErrorMessage = null
        setStateLocked(
            if (reconnectAttempts > 0) VoiceSessionState.RECONNECTING else VoiceSessionState.CONNECTING,
            null
        )
        audioEngine.startPlayback()
        liveClient.connect(
            apiKey = prefs.apiKey,
            model = prefs.model,
            voice = prefs.voice,
            systemPrompt = buildSystemPrompt(),
            enableTools = useTools
        )
    }

    private fun cancelPendingReconnectLocked() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    private fun handleSpeakingChanged(speaking: Boolean) {
        synchronized(stateLock) {
            val st = currentState
            if (st == VoiceSessionState.IDLE || st == VoiceSessionState.ERROR) return
            if (speaking) {
                setStateLocked(VoiceSessionState.SPEAKING, null)
            } else {
                val next = when {
                    wantMicActive && audioEngine.getDiagnostics().isRecording -> VoiceSessionState.LISTENING
                    liveClient.isReady -> VoiceSessionState.CONNECTED
                    else -> VoiceSessionState.IDLE
                }
                setStateLocked(next, null)
            }
        }
    }

    private fun setState(state: VoiceSessionState, message: String?) {
        synchronized(stateLock) {
            setStateLocked(state, message)
        }
    }

    private fun setStateLocked(state: VoiceSessionState, message: String?) {
        stateRef.set(state)
        callback.onStateChanged(state, message)
    }

    // ── GeminiLiveClient.Listener ──

    override fun onConnected() {
        synchronized(stateLock) {
            if (userCancelled) {
                liveClient.disconnect(notifyClose = false)
                return
            }
            reconnectAttempts = 0
            setStateLocked(VoiceSessionState.CONNECTED, null)

            if (wantMicActive) {
                if (audioEngine.startRecording()) {
                    setStateLocked(VoiceSessionState.LISTENING, null)
                } else {
                    wantMicActive = false
                    val err = "Microphone failed to start"
                    setStateLocked(VoiceSessionState.ERROR, err)
                    callback.onSessionError(err)
                    return
                }
            }

            while (pendingTextQueue.isNotEmpty()) {
                val msg = pendingTextQueue.removeFirst()
                liveClient.sendTextMessage(msg)
                if (!wantMicActive) {
                    setStateLocked(VoiceSessionState.PROCESSING, null)
                }
            }
        }
    }

    override fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int) {
        if (userCancelled) return
        audioEngine.enqueuePcm(pcmBytes, sampleRateHz)
    }

    override fun onInputTranscript(text: String) {
        callback.onInputTranscript(text)
    }

    override fun onOutputTranscript(text: String) {
        callback.onOutputTranscript(text)
    }

    override fun onToolCall(callId: String, name: String, args: JSONObject) {
        synchronized(stateLock) {
            if (currentState != VoiceSessionState.IDLE) {
                setStateLocked(VoiceSessionState.PROCESSING, "Running $name…")
            }
        }
        toolExecutor.execute {
            val result = try {
                executeToolAsync(callId, name, args)
            } catch (e: Exception) {
                "Tool error ($name): ${e.message}"
            }
            liveClient.sendToolResponse(callId, name, result)
            synchronized(stateLock) {
                if (currentState == VoiceSessionState.PROCESSING && liveClient.isReady) {
                    val next = if (wantMicActive) VoiceSessionState.LISTENING else VoiceSessionState.CONNECTED
                    setStateLocked(next, null)
                }
            }
        }
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        callback.onInterrupted()
        synchronized(stateLock) {
            if (wantMicActive && liveClient.isReady) {
                setStateLocked(VoiceSessionState.LISTENING, null)
            }
        }
    }

    override fun onTurnComplete() {
        audioEngine.markTurnComplete()
        callback.onTurnComplete()
        synchronized(stateLock) {
            if (currentState == VoiceSessionState.PROCESSING && liveClient.isReady) {
                val next = if (wantMicActive) VoiceSessionState.LISTENING else VoiceSessionState.CONNECTED
                setStateLocked(next, null)
            }
        }
    }

    override fun onError(message: String, closeCode: Int) {
        val transientDisconnect = !userCancelled &&
            (closeCode == 0 || closeCode == 1006 || closeCode == 1011 ||
                message.contains("GoAway", ignoreCase = true) ||
                message.contains("reset", ignoreCase = true) ||
                message.contains("closed", ignoreCase = true)) &&
            closeCode != 1007 &&
            closeCode != 1008 &&
            !message.contains("API key", ignoreCase = true)

        synchronized(stateLock) {
            audioEngine.stopRecording()
            if (transientDisconnect && reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                reconnectAttempts++
                setStateLocked(
                    VoiceSessionState.RECONNECTING,
                    "Reconnecting ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)…"
                )
                val delayMs = 1200L * reconnectAttempts
                val r = Runnable {
                    synchronized(stateLock) {
                        if (!userCancelled) {
                            connectLocked(useTools = !prefs.v1MinimalVoiceMode)
                        }
                    }
                }
                pendingReconnectRunnable = r
                mainHandler.postDelayed(r, delayMs)
                return
            }

            wantMicActive = false
            lastErrorMessage = message
            setStateLocked(VoiceSessionState.ERROR, message)
        }
        callback.onSessionError(message)
    }

    override fun onClosed(reason: String, code: Int) {
        synchronized(stateLock) {
            audioEngine.stopRecording()
            wantMicActive = false
            if (currentState != VoiceSessionState.ERROR) {
                setStateLocked(VoiceSessionState.IDLE, null)
            }
        }
    }

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 2
    }
}
