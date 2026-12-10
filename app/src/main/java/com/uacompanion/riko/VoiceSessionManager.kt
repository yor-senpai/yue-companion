package com.uacompanion.riko

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

enum class VoiceSessionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    LISTENING,
    USER_SPEAKING,
    PROCESSING,
    YUE_SPEAKING,
    RECONNECTING,
    ERROR,
    STOPPING
}

enum class YueEmotion(val wireName: String, val label: String) {
    CALM("calm", "Calm"),
    HAPPY("happy", "Happy"),
    CURIOUS("curious", "Curious"),
    SURPRISED("surprised", "Surprised"),
    THINKING("thinking", "Thinking"),
    SAD("sad", "Sad"),
    CONFIDENT("confident", "Confident"),
    EXCITED("excited", "Excited"),
    NEUTRAL("neutral", "Neutral")
}

/**
 * Pure Kotlin strict transition table preventing conflicting or stale state transitions.
 */
object VoiceStateMachine {
    private val VALID_TRANSITIONS: Map<VoiceSessionState, Set<VoiceSessionState>> = mapOf(
        VoiceSessionState.IDLE to setOf(
            VoiceSessionState.CONNECTING,
            VoiceSessionState.ERROR
        ),
        VoiceSessionState.CONNECTING to setOf(
            VoiceSessionState.CONNECTED,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.CONNECTED to setOf(
            VoiceSessionState.LISTENING,
            VoiceSessionState.USER_SPEAKING,
            VoiceSessionState.PROCESSING,
            VoiceSessionState.YUE_SPEAKING,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.LISTENING to setOf(
            VoiceSessionState.USER_SPEAKING,
            VoiceSessionState.PROCESSING,
            VoiceSessionState.YUE_SPEAKING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.USER_SPEAKING to setOf(
            VoiceSessionState.PROCESSING,
            VoiceSessionState.LISTENING,
            VoiceSessionState.YUE_SPEAKING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.PROCESSING to setOf(
            VoiceSessionState.YUE_SPEAKING,
            VoiceSessionState.LISTENING,
            VoiceSessionState.USER_SPEAKING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.YUE_SPEAKING to setOf(
            VoiceSessionState.LISTENING,
            VoiceSessionState.USER_SPEAKING,
            VoiceSessionState.PROCESSING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.RECONNECTING to setOf(
            VoiceSessionState.CONNECTING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.LISTENING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
        ),
        VoiceSessionState.ERROR to setOf(
            VoiceSessionState.CONNECTING,
            VoiceSessionState.STOPPING,
            VoiceSessionState.IDLE
        ),
        VoiceSessionState.STOPPING to setOf(
            VoiceSessionState.IDLE
        )
    )

    fun canTransition(from: VoiceSessionState, to: VoiceSessionState): Boolean {
        if (from == to) return true
        return VALID_TRANSITIONS[from]?.contains(to) == true
    }

    fun isActiveSession(state: VoiceSessionState): Boolean {
        return state != VoiceSessionState.IDLE &&
            state != VoiceSessionState.ERROR &&
            state != VoiceSessionState.STOPPING
    }
}

/**
 * Derives avatar emotional expression directly from real conversation transcript context
 * and tool/session state rather than random triggers.
 */
object EmotionContextAnalyzer {
    fun inferFromTranscript(text: String, fallback: YueEmotion = YueEmotion.CALM): YueEmotion {
        val low = text.trim().lowercase(Locale.US)
        if (low.isBlank()) return fallback

        return when {
            listOf("awesome", "amazing", "yay", "woohoo", "excited", "can't wait", "fantastic", "incredible")
                .any { low.contains(it) } || low.count { it == '!' } >= 2 -> YueEmotion.EXCITED

            listOf("whoa", "wow", "wait what", "really?", "no way", "unexpected", "surprised")
                .any { low.contains(it) } || low.contains("!?") -> YueEmotion.SURPRISED

            listOf("sorry", "unfortunately", "sad", "apologize", "couldn't", "failed", "error", "bad news", "miss ")
                .any { low.contains(it) } -> YueEmotion.SAD

            listOf("happy", "glad", "love", "great", "wonderful", "nice", "welcome", "pleased", "haha", "smile")
                .any { low.contains(it) } -> YueEmotion.HAPPY

            listOf("done", "verified", "confirmed", "ready", "completed", "saved", "set for", "got it", "all set")
                .any { low.contains(it) } -> YueEmotion.CONFIDENT

            listOf("let me check", "thinking", "analyzing", "looking up", "searching", "hmm", "checking")
                .any { low.contains(it) } -> YueEmotion.THINKING

            low.contains("?") || listOf("wonder", "curious", "tell me", "how about", "why ", "what if")
                .any { low.contains(it) } -> YueEmotion.CURIOUS

            else -> fallback
        }
    }

    fun defaultForState(state: VoiceSessionState): YueEmotion {
        return when (state) {
            VoiceSessionState.IDLE, VoiceSessionState.CONNECTED, VoiceSessionState.STOPPING -> YueEmotion.CALM
            VoiceSessionState.LISTENING, VoiceSessionState.USER_SPEAKING -> YueEmotion.CURIOUS
            VoiceSessionState.PROCESSING, VoiceSessionState.CONNECTING, VoiceSessionState.RECONNECTING -> YueEmotion.THINKING
            VoiceSessionState.YUE_SPEAKING -> YueEmotion.HAPPY
            VoiceSessionState.ERROR -> YueEmotion.SAD
        }
    }
}

/**
 * Centralized Voice Session Manager restoring Version 1 Gemini Live WebSocket pipeline
 * with a strict 10-state machine, single AudioRecord owner, AudioFocus lifecycle,
 * client-side VAD + pre-roll buffering, real-time lip-sync extraction, and bounded reconnects.
 */
class VoiceSessionManager(
    context: Context,
    private val prefs: Prefs,
    private val buildSystemPrompt: () -> String,
    private val executeToolAsync: (callId: String, name: String, args: JSONObject) -> String,
    private val callback: Callback
) : GeminiLiveClient.Listener {

    interface Callback {
        fun onStateChanged(state: VoiceSessionState, statusMessage: String?)
        fun onLipSyncFrame(frame: LipSyncFrame)
        fun onMicInputLevel(level: Float)
        fun onEmotionChanged(emotion: YueEmotion)
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onTurnComplete()
        fun onInterrupted()
        fun onSessionError(message: String)
    }

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val toolExecutor = Executors.newSingleThreadExecutor()

    private val liveClient: GeminiLiveClient = GeminiLiveClient(this)
    private val audioEngine: AudioEngine = AudioEngine(
        context = context,
        onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
        onUserSpeechStarted = { handleUserSpeechStarted() },
        onUserSpeechEnded = { handleUserSpeechEnded() },
        onBargeInDetected = { handleBargeInDetected() },
        onLipSyncFrame = { frame -> callback.onLipSyncFrame(frame) },
        onSpeakingChanged = { speaking -> handleSpeakingChanged(speaking) },
        onMicLevel = { level ->
            val st = currentState
            if (st == VoiceSessionState.LISTENING || st == VoiceSessionState.USER_SPEAKING) {
                callback.onMicInputLevel(level)
            }
        },
        onMicError = { err ->
            synchronized(stateLock) {
                if (liveSessionActive) {
                    liveSessionActive = false
                    audioEngine.stopPlayback()
                    audioEngine.abandonAudioFocus()
                    liveClient.disconnect(notifyClose = false)
                    lastErrorMessage = err
                    transitionLocked(VoiceSessionState.ERROR, err)
                }
            }
            callback.onSessionError(err)
        },
        onAudioFocusLost = { transient ->
            handleAudioFocusChange(transient)
        }
    )

    private val stateRef = AtomicReference(VoiceSessionState.IDLE)
    val currentState: VoiceSessionState get() = stateRef.get()

    @Volatile
    private var liveSessionActive = false

    @Volatile
    private var userCancelled = false

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var lastErrorMessage: String? = null

    @Volatile
    private var currentEmotion: YueEmotion = YueEmotion.CALM

    private val pendingTextQueue = ArrayDeque<String>()

    @Volatile
    private var pendingReconnectRunnable: Runnable? = null

    fun isLiveSessionOn(): Boolean = liveSessionActive && VoiceStateMachine.isActiveSession(currentState)

    fun isMicStreaming(): Boolean {
        val d = audioEngine.getDiagnostics()
        return d.isRecording && !d.isMicMuted
    }

    fun isMicMuted(): Boolean = audioEngine.isMicMuted()

    fun isSpeakerMuted(): Boolean = audioEngine.isSpeakerMuted()

    fun isWebSocketReady(): Boolean = liveClient.isReady

    fun getLastWsStatus(): String = liveClient.lastWsStatus

    fun getWsCounters(): Pair<Long, Long> = liveClient.wsFramesSent to liveClient.wsFramesReceived

    fun getAudioDiagnostics(): AudioDiagnostics = audioEngine.getDiagnostics()

    fun getCurrentEmotion(): YueEmotion = currentEmotion

    /**
     * Prominent Live Session ON toggle: opens one persistent WebSocket + single persistent mic capture.
     */
    fun startLiveSession(): Boolean {
        if (prefs.apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Configure it in Profile & Memory."
            synchronized(stateLock) {
                transitionLocked(VoiceSessionState.ERROR, msg)
            }
            callback.onSessionError(msg)
            return false
        }

        synchronized(stateLock) {
            val st = currentState
            if (liveSessionActive && VoiceStateMachine.isActiveSession(st)) {
                if (audioEngine.isMicMuted()) {
                    audioEngine.setMicMuted(false)
                    if (liveClient.isReady && st == VoiceSessionState.CONNECTED) {
                        transitionLocked(VoiceSessionState.LISTENING, null)
                    }
                }
                return true
            }
            if (st == VoiceSessionState.CONNECTING || st == VoiceSessionState.RECONNECTING || st == VoiceSessionState.STOPPING) {
                return true
            }

            userCancelled = false
            liveSessionActive = true
            reconnectAttempts = 0
            modelFallbackAttempted = false
            audioEngine.setMicMuted(false)
            audioEngine.requestAudioFocus()
            connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            return true
        }
    }

    /**
     * Prominent Live Session OFF toggle: cleanly closes WebSocket, stops mic/playback, releases AudioFocus.
     */
    fun endLiveSession() {
        synchronized(stateLock) {
            userCancelled = true
            liveSessionActive = false
            pendingTextQueue.clear()
            cancelPendingReconnectLocked()
            if (currentState != VoiceSessionState.IDLE) {
                transitionLocked(VoiceSessionState.STOPPING, "Ending live session…")
            }
            audioEngine.stopRecording()
            audioEngine.stopPlayback()
            audioEngine.abandonAudioFocus()
            liveClient.disconnect(notifyClose = false)
            transitionLocked(VoiceSessionState.IDLE, null)
        }
    }

    fun toggleLiveSession(): Boolean {
        return if (isLiveSessionOn()) {
            endLiveSession()
            false
        } else {
            startLiveSession()
        }
    }

    /**
     * Mic button inside Live Session mode NEVER acts as push-to-talk; it toggles mic mute/unmute
     * while preserving the WebSocket and AudioRecord session cleanly.
     */
    fun toggleMicMute(): Boolean {
        if (!isLiveSessionOn()) {
            return startLiveSession()
        }
        synchronized(stateLock) {
            val nextMuted = !audioEngine.isMicMuted()
            audioEngine.setMicMuted(nextMuted)
            if (nextMuted) {
                if (liveClient.isReady) {
                    liveClient.sendAudioStreamEnd()
                }
                val nextState = if (audioEngine.getDiagnostics().isPlaying) {
                    VoiceSessionState.YUE_SPEAKING
                } else {
                    VoiceSessionState.CONNECTED
                }
                transitionLocked(nextState, "Mic muted")
            } else {
                if (!audioEngine.getDiagnostics().isRecording) {
                    if (!audioEngine.startRecording()) {
                        val msg = "Unable to open device microphone"
                        transitionLocked(VoiceSessionState.ERROR, msg)
                        callback.onSessionError(msg)
                        return false
                    }
                }
                val nextState = if (audioEngine.getDiagnostics().isPlaying) {
                    VoiceSessionState.YUE_SPEAKING
                } else {
                    VoiceSessionState.LISTENING
                }
                transitionLocked(nextState, null)
            }
            return !nextMuted
        }
    }

    fun setSpeakerMuted(muted: Boolean) {
        audioEngine.setSpeakerMuted(muted)
    }

    @Volatile
    private var modelFallbackAttempted = false

    fun sendTextTurn(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (prefs.apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Configure it in Profile & Memory."
            synchronized(stateLock) {
                transitionLocked(VoiceSessionState.ERROR, msg)
            }
            callback.onSessionError(msg)
            return false
        }
        synchronized(stateLock) {
            userCancelled = false
            updateEmotionLocked(EmotionContextAnalyzer.inferFromTranscript(clean, YueEmotion.THINKING))
            if (liveClient.isReady) {
                transitionLocked(VoiceSessionState.PROCESSING, null)
                return liveClient.sendTextMessage(clean)
            }
            pendingTextQueue.addLast(clean)
            if (!liveClient.isConnectingNow) {
                audioEngine.requestAudioFocus()
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            }
            return true
        }
    }

    fun release() {
        endLiveSession()
        audioEngine.release()
        toolExecutor.shutdownNow()
    }

    private fun connectLocked(useTools: Boolean) {
        cancelPendingReconnectLocked()
        lastErrorMessage = null
        val target = if (reconnectAttempts > 0) VoiceSessionState.RECONNECTING else VoiceSessionState.CONNECTING
        transitionLocked(target, if (reconnectAttempts > 0) "Reconnecting ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)…" else null)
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

    private fun handleUserSpeechStarted() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            if (currentState == VoiceSessionState.LISTENING || currentState == VoiceSessionState.CONNECTED) {
                transitionLocked(VoiceSessionState.USER_SPEAKING, null)
            }
        }
    }

    private fun handleUserSpeechEnded() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            // Keep V1 continuous audio streaming unbroken across pauses so Gemini server VAD never truncates utterances;
            // only transition UI/state cleanly to PROCESSING while waiting for model response.
            if (currentState == VoiceSessionState.USER_SPEAKING) {
                transitionLocked(VoiceSessionState.PROCESSING, null)
            }
        }
    }

    private fun handleBargeInDetected() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            audioEngine.interruptPlayback()
            transitionLocked(VoiceSessionState.USER_SPEAKING, null)
        }
    }

    private fun handleSpeakingChanged(speaking: Boolean) {
        synchronized(stateLock) {
            val st = currentState
            if (st == VoiceSessionState.IDLE || st == VoiceSessionState.ERROR || st == VoiceSessionState.STOPPING) return
            if (speaking) {
                transitionLocked(VoiceSessionState.YUE_SPEAKING, null)
            } else {
                val next = when {
                    liveSessionActive && !audioEngine.isMicMuted() && audioEngine.getDiagnostics().isRecording && liveClient.isReady ->
                        VoiceSessionState.LISTENING
                    liveClient.isReady -> VoiceSessionState.CONNECTED
                    else -> VoiceSessionState.IDLE
                }
                transitionLocked(next, null)
            }
        }
    }

    private fun handleAudioFocusChange(transient: Boolean) {
        synchronized(stateLock) {
            if (!liveSessionActive) return
            if (transient) {
                transitionLocked(VoiceSessionState.CONNECTED, "Audio interrupted by system")
            } else if (!audioEngine.getDiagnostics().audioFocusState.startsWith("Granted")) {
                // Permanent focus loss (e.g., phone call or music app started externally)
                if (audioEngine.getDiagnostics().audioFocusState == "Lost") {
                    endLiveSession()
                }
            } else if (currentState == VoiceSessionState.CONNECTED && !audioEngine.isMicMuted()) {
                transitionLocked(VoiceSessionState.LISTENING, null)
            }
        }
    }

    private fun transitionLocked(target: VoiceSessionState, message: String?) {
        val current = stateRef.get()
        if (!VoiceStateMachine.canTransition(current, target)) {
            if (target == VoiceSessionState.ERROR || target == VoiceSessionState.STOPPING || target == VoiceSessionState.IDLE) {
                stateRef.set(target)
            } else {
                return
            }
        } else {
            stateRef.set(target)
        }
        updateEmotionLocked(EmotionContextAnalyzer.defaultForState(target))
        callback.onStateChanged(target, message)
    }

    private fun updateEmotionLocked(emotion: YueEmotion) {
        if (currentEmotion != emotion) {
            currentEmotion = emotion
            callback.onEmotionChanged(emotion)
        }
    }

    // ── GeminiLiveClient.Listener ──

    override fun onConnected() {
        synchronized(stateLock) {
            if (userCancelled) {
                liveClient.disconnect(notifyClose = false)
                transitionLocked(VoiceSessionState.IDLE, null)
                return
            }
            reconnectAttempts = 0
            audioEngine.startPlayback()
            transitionLocked(VoiceSessionState.CONNECTED, null)

            if (liveSessionActive) {
                if (audioEngine.startRecording()) {
                    if (!audioEngine.isMicMuted()) {
                        transitionLocked(VoiceSessionState.LISTENING, null)
                    }
                } else {
                    liveSessionActive = false
                    audioEngine.stopPlayback()
                    audioEngine.abandonAudioFocus()
                    liveClient.disconnect(notifyClose = false)
                    val err = "Microphone failed to start"
                    transitionLocked(VoiceSessionState.ERROR, err)
                    callback.onSessionError(err)
                    return
                }
            }

            while (pendingTextQueue.isNotEmpty()) {
                val msg = pendingTextQueue.removeFirst()
                liveClient.sendTextMessage(msg)
                if (!liveSessionActive) {
                    transitionLocked(VoiceSessionState.PROCESSING, null)
                }
            }
        }
    }

    override fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int) {
        if (userCancelled) return
        audioEngine.enqueuePcm(pcmBytes, sampleRateHz)
    }

    override fun onInputTranscript(text: String) {
        synchronized(stateLock) {
            val inferred = EmotionContextAnalyzer.inferFromTranscript(text, currentEmotion)
            updateEmotionLocked(inferred)
        }
        callback.onInputTranscript(text)
    }

    override fun onOutputTranscript(text: String) {
        synchronized(stateLock) {
            val inferred = EmotionContextAnalyzer.inferFromTranscript(text, YueEmotion.HAPPY)
            updateEmotionLocked(inferred)
        }
        callback.onOutputTranscript(text)
    }

    override fun onToolCall(callId: String, name: String, args: JSONObject) {
        synchronized(stateLock) {
            if (VoiceStateMachine.isActiveSession(currentState)) {
                transitionLocked(VoiceSessionState.PROCESSING, "Running $name…")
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
                    val next = if (liveSessionActive && !audioEngine.isMicMuted()) {
                        VoiceSessionState.LISTENING
                    } else {
                        VoiceSessionState.CONNECTED
                    }
                    transitionLocked(next, null)
                }
            }
        }
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        callback.onInterrupted()
        synchronized(stateLock) {
            if (liveSessionActive && !audioEngine.isMicMuted() && liveClient.isReady) {
                transitionLocked(VoiceSessionState.LISTENING, null)
            }
        }
    }

    override fun onTurnComplete() {
        audioEngine.markTurnComplete()
        callback.onTurnComplete()
        synchronized(stateLock) {
            if (currentState == VoiceSessionState.PROCESSING && liveClient.isReady && !audioEngine.getDiagnostics().isPlaying) {
                val next = if (liveSessionActive && !audioEngine.isMicMuted()) {
                    VoiceSessionState.LISTENING
                } else {
                    VoiceSessionState.CONNECTED
                }
                transitionLocked(next, null)
            }
        }
    }

    override fun onError(message: String, closeCode: Int) {
        val isContentAudioOrModelMismatch = closeCode == 1007 &&
            (message.contains("CONTENT_TYPE_AUDIO", ignoreCase = true) ||
                message.contains("not supported for this model", ignoreCase = true) ||
                message.contains("not found", ignoreCase = true))

        if (!userCancelled && isContentAudioOrModelMismatch && !modelFallbackAttempted &&
            prefs.model != Prefs.DEFAULT_MODEL
        ) {
            modelFallbackAttempted = true
            prefs.model = Prefs.DEFAULT_MODEL
            synchronized(stateLock) {
                cancelPendingReconnectLocked()
                audioEngine.stopRecording()
                transitionLocked(VoiceSessionState.RECONNECTING, "Switching to ${Prefs.DEFAULT_MODEL.removePrefix("models/")}…")
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            }
            return
        }

        val transientDisconnect = !userCancelled &&
            (closeCode == 0 || closeCode == 1006 || closeCode == 1011 ||
                message.contains("GoAway", ignoreCase = true) ||
                message.contains("reset", ignoreCase = true) ||
                message.contains("closed", ignoreCase = true) ||
                message.contains("timeout", ignoreCase = true)) &&
            closeCode != 1007 &&
            closeCode != 1008 &&
            closeCode != 401 &&
            closeCode != 403 &&
            !message.contains("API key", ignoreCase = true)

        synchronized(stateLock) {
            cancelPendingReconnectLocked()
            audioEngine.stopRecording()
            if (transientDisconnect && reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                reconnectAttempts++
                transitionLocked(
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

            liveSessionActive = false
            audioEngine.stopPlayback()
            audioEngine.abandonAudioFocus()
            liveClient.disconnect(notifyClose = false)
            lastErrorMessage = message
            transitionLocked(VoiceSessionState.ERROR, message)
        }
        callback.onSessionError(message)
    }

    override fun onClosed(reason: String, code: Int) {
        synchronized(stateLock) {
            cancelPendingReconnectLocked()
            audioEngine.stopRecording()
            audioEngine.stopPlayback()
            audioEngine.abandonAudioFocus()
            liveSessionActive = false
            if (currentState != VoiceSessionState.ERROR) {
                transitionLocked(VoiceSessionState.IDLE, null)
            }
        }
    }

    companion object {
        private const val MAX_RECONNECT_ATTEMPTS = 2
    }
}
