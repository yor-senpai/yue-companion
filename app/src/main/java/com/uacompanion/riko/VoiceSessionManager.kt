package com.uacompanion.riko

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

enum class VoiceSessionState {
    IDLE,
    WAKE_WORD_DETECTED,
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
            VoiceSessionState.WAKE_WORD_DETECTED,
            VoiceSessionState.CONNECTING,
            VoiceSessionState.ERROR
        ),
        VoiceSessionState.WAKE_WORD_DETECTED to setOf(
            VoiceSessionState.CONNECTING,
            VoiceSessionState.CONNECTED,
            VoiceSessionState.LISTENING,
            VoiceSessionState.YUE_SPEAKING,
            VoiceSessionState.ERROR,
            VoiceSessionState.STOPPING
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
            VoiceSessionState.WAKE_WORD_DETECTED,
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
            VoiceSessionState.WAKE_WORD_DETECTED, VoiceSessionState.LISTENING, VoiceSessionState.USER_SPEAKING -> YueEmotion.CURIOUS
            VoiceSessionState.PROCESSING, VoiceSessionState.CONNECTING, VoiceSessionState.RECONNECTING -> YueEmotion.THINKING
            VoiceSessionState.YUE_SPEAKING -> YueEmotion.HAPPY
            VoiceSessionState.ERROR -> YueEmotion.SAD
        }
    }
}

/**
 * Centralized Voice Session Manager owning the Gemini Live WebSocket pipeline,
 * strict state machine, AudioFocus & single AudioRecord owner, client-side VAD + barge-in,
 * model-capability validation, exponential backoff reconnects, wake-voice consistency,
 * and per-stage latency tracking.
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

    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectExecutor = Executors.newSingleThreadExecutor()
    private val toolExecutor = Executors.newSingleThreadExecutor()

    private val liveClient: GeminiLiveClient = GeminiLiveClient(this)
    private val audioEngine: AudioEngine = AudioEngine(
        context = appContext,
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
            emitErrorOnce(err)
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

    @Volatile
    private var activeConnectModel: String = prefs.model

    @Volatile
    private var wsConnectStartMs: Long = 0L

    @Volatile
    private var responseWaitStartMs: Long = 0L

    @Volatile
    private var recordedFirstAudioForTurn = false

    // Captures Yue's real Gemini voice ("Ji, kya hua <Name>?") once so future wakes replay zero-latency
    @Volatile
    private var wakeGreetInstructionPending: String? = null

    @Volatile
    private var recordingWakeCacheKey: String? = null
    private var wakeCachePcmBuffer: ByteArrayOutputStream? = null

    private val attemptedLiveModels = LinkedHashSet<String>()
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

    private fun wakeCacheFileFor(voice: String, greeting: String): File {
        val dir = File(appContext.filesDir, "wake_cache").apply { mkdirs() }
        val hash = "${voice.lowercase(Locale.US)}:${greeting.trim()}".hashCode().toUInt().toString(16)
        return File(dir, "wake_${hash}.pcm")
    }

    /**
     * Triggered by "Hey Yue": replays cached real Gemini voice greeting if available (0ms),
     * otherwise transitions cleanly through WAKE_WORD_DETECTED -> CONNECTING and asks Yue's
     * configured Gemini voice to speak the greeting consistently (never Android system TTS!).
     */
    fun startLiveSessionFromWake(greetingText: String): Boolean {
        if (prefs.apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Configure it in Profile & Memory."
            synchronized(stateLock) { transitionLocked(VoiceSessionState.ERROR, msg) }
            emitErrorOnce(msg)
            return false
        }

        val cacheFile = wakeCacheFileFor(prefs.voice, greetingText)
        val cachedPcm = if (cacheFile.exists() && cacheFile.length() in 1600L..384_000L) {
            try {
                cacheFile.readBytes()
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        synchronized(stateLock) {
            val st = currentState
            if (liveSessionActive && VoiceStateMachine.isActiveSession(st)) {
                if (cachedPcm != null) {
                    audioEngine.startPlayback(24000)
                    audioEngine.enqueuePcm(cachedPcm, 24000)
                } else {
                    wakeGreetInstructionPending = buildWakePromptInstruction(greetingText)
                    if (liveClient.isReady) {
                        val inst = wakeGreetInstructionPending
                        wakeGreetInstructionPending = null
                        if (inst != null) liveClient.sendTextMessage(inst)
                    }
                }
                return true
            }

            userCancelled = false
            liveSessionActive = true
            reconnectAttempts = 0
            attemptedLiveModels.clear()
            audioEngine.setMicMuted(false)
            audioEngine.requestAudioFocus()
            transitionLocked(VoiceSessionState.WAKE_WORD_DETECTED, greetingText)

            if (cachedPcm != null) {
                audioEngine.startPlayback(24000)
                audioEngine.enqueuePcm(cachedPcm, 24000)
                audioEngine.markTurnComplete()
                wakeGreetInstructionPending = null
                recordingWakeCacheKey = null
            } else {
                recordingWakeCacheKey = cacheFile.absolutePath
                wakeCachePcmBuffer = ByteArrayOutputStream()
                wakeGreetInstructionPending = buildWakePromptInstruction(greetingText)
            }
            connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            return true
        }
    }

    private fun buildWakePromptInstruction(greetingText: String): String {
        return "Wake word detected! Respond immediately in ONE warm playful Hindi sentence saying exactly: '$greetingText' — then pause and wait for the user's request."
    }

    /**
     * Prominent Live Session ON toggle: opens one persistent WebSocket + single persistent mic capture.
     */
    fun startLiveSession(): Boolean {
        if (prefs.apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Configure it in Profile & Memory."
            synchronized(stateLock) {
                transitionLocked(VoiceSessionState.ERROR, msg)
            }
            emitErrorOnce(msg)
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
            attemptedLiveModels.clear()
            wakeGreetInstructionPending = null
            recordingWakeCacheKey = null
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
            wakeGreetInstructionPending = null
            recordingWakeCacheKey = null
            wakeCachePcmBuffer = null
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
                        emitErrorOnce(msg)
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

    fun sendTextTurn(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (prefs.apiKey.isBlank()) {
            val msg = "Gemini API Key missing. Configure it in Profile & Memory."
            synchronized(stateLock) {
                transitionLocked(VoiceSessionState.ERROR, msg)
            }
            emitErrorOnce(msg)
            return false
        }
        synchronized(stateLock) {
            userCancelled = false
            responseWaitStartMs = System.currentTimeMillis()
            recordedFirstAudioForTurn = false
            updateEmotionLocked(EmotionContextAnalyzer.inferFromTranscript(clean, YueEmotion.THINKING))
            if (liveClient.isReady) {
                transitionLocked(VoiceSessionState.PROCESSING, null)
                return liveClient.sendTextMessage(clean)
            }
            pendingTextQueue.addLast(clean)
            if (!liveClient.isConnectingNow) {
                attemptedLiveModels.clear()
                audioEngine.requestAudioFocus()
                connectLocked(useTools = !prefs.v1MinimalVoiceMode)
            }
            return true
        }
    }

    fun release() {
        endLiveSession()
        audioEngine.release()
        connectExecutor.shutdownNow()
        toolExecutor.shutdownNow()
    }

    private fun connectLocked(useTools: Boolean, forcedModel: String? = null) {
        cancelPendingReconnectLocked()
        lastErrorMessage = null
        val target = if (reconnectAttempts > 0) VoiceSessionState.RECONNECTING else VoiceSessionState.CONNECTING
        val label = if (reconnectAttempts > 0) {
            "Reconnecting ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)…"
        } else null
        transitionLocked(target, label)

        wsConnectStartMs = System.currentTimeMillis()
        connectExecutor.execute {
            val keySnap: String
            val prefModelSnap: String
            val voiceSnap: String
            val promptSnap: String
            synchronized(stateLock) {
                if (userCancelled) return@execute
                keySnap = prefs.apiKey
                prefModelSnap = forcedModel ?: prefs.model
                voiceSnap = prefs.voice
                promptSnap = buildSystemPrompt()
            }

            val validatedModel = GeminiModelCatalog.resolveValidatedLiveModel(keySnap, prefModelSnap)
            if (validatedModel != prefs.model) {
                prefs.model = validatedModel
            }
            synchronized(stateLock) {
                if (userCancelled) return@execute
                activeConnectModel = validatedModel
                attemptedLiveModels.add(GeminiModelCatalog.normalizeModelName(validatedModel))
                liveClient.connect(
                    apiKey = keySnap,
                    model = validatedModel,
                    voice = voiceSnap,
                    systemPrompt = promptSnap,
                    enableTools = useTools
                )
            }
        }
    }

    private fun cancelPendingReconnectLocked() {
        pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReconnectRunnable = null
    }

    private fun handleUserSpeechStarted() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            recordingWakeCacheKey = null
            wakeCachePcmBuffer = null
            if (currentState == VoiceSessionState.LISTENING || currentState == VoiceSessionState.CONNECTED) {
                transitionLocked(VoiceSessionState.USER_SPEAKING, null)
            }
        }
    }

    private fun handleUserSpeechEnded() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            responseWaitStartMs = System.currentTimeMillis()
            recordedFirstAudioForTurn = false
            if (currentState == VoiceSessionState.USER_SPEAKING) {
                transitionLocked(VoiceSessionState.PROCESSING, null)
            }
        }
    }

    private fun handleBargeInDetected() {
        synchronized(stateLock) {
            if (!liveSessionActive || userCancelled) return
            recordingWakeCacheKey = null
            wakeCachePcmBuffer = null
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

    private fun emitErrorOnce(message: String) {
        if (PipelineMetricsTracker.shouldEmitError(message)) {
            callback.onSessionError(message)
        }
    }

    // ── GeminiLiveClient.Listener ──

    override fun onConnected() {
        if (wsConnectStartMs > 0L) {
            PipelineMetricsTracker.recordStageLatency("ws_connect", System.currentTimeMillis() - wsConnectStartMs)
            wsConnectStartMs = 0L
        }
        PipelineMetricsTracker.resetErrorDeduplicator()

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
                    emitErrorOnce(err)
                    return
                }
            }

            val wakeInst = wakeGreetInstructionPending
            if (!wakeInst.isNullOrBlank()) {
                wakeGreetInstructionPending = null
                responseWaitStartMs = System.currentTimeMillis()
                recordedFirstAudioForTurn = false
                liveClient.sendTextMessage(wakeInst)
                transitionLocked(VoiceSessionState.PROCESSING, null)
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
        if (!recordedFirstAudioForTurn && responseWaitStartMs > 0L) {
            recordedFirstAudioForTurn = true
            PipelineMetricsTracker.recordStageLatency(
                "live_first_audio",
                System.currentTimeMillis() - responseWaitStartMs
            )
        }
        val cachePath = recordingWakeCacheKey
        val cacheBuf = wakeCachePcmBuffer
        if (cachePath != null && cacheBuf != null && sampleRateHz == 24000) {
            if (cacheBuf.size() + pcmBytes.size <= 320_000) {
                cacheBuf.write(pcmBytes)
            }
        }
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
        recordingWakeCacheKey = null
        wakeCachePcmBuffer = null
        synchronized(stateLock) {
            if (VoiceStateMachine.isActiveSession(currentState)) {
                transitionLocked(VoiceSessionState.PROCESSING, "Running $name…")
            }
        }
        toolExecutor.execute {
            val toolStartMs = System.currentTimeMillis()
            val result = try {
                executeToolAsync(callId, name, args)
            } catch (e: Exception) {
                "Tool error ($name): ${e.message}"
            }
            PipelineMetricsTracker.recordStageLatency("tool_exec", System.currentTimeMillis() - toolStartMs)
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
        recordingWakeCacheKey = null
        wakeCachePcmBuffer = null
        audioEngine.interruptPlayback()
        callback.onInterrupted()
        synchronized(stateLock) {
            if (liveSessionActive && !audioEngine.isMicMuted() && liveClient.isReady) {
                transitionLocked(VoiceSessionState.LISTENING, null)
            }
        }
    }

    override fun onTurnComplete() {
        val cachePath = recordingWakeCacheKey
        val cacheBuf = wakeCachePcmBuffer
        recordingWakeCacheKey = null
        wakeCachePcmBuffer = null
        if (cachePath != null && cacheBuf != null && cacheBuf.size() > 3200) {
            try {
                File(cachePath).writeBytes(cacheBuf.toByteArray())
            } catch (_: Exception) {
            }
        }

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
        val classified = GeminiModelCatalog.classifyError(closeCode, message)

        if (!userCancelled && classified.shouldFallbackModel) {
            val nextCandidate = GeminiModelCatalog.getLiveModelFallbackList(prefs.apiKey, activeConnectModel)
                .firstOrNull { GeminiModelCatalog.normalizeModelName(it) !in attemptedLiveModels }
            if (nextCandidate != null) {
                prefs.model = nextCandidate
                synchronized(stateLock) {
                    cancelPendingReconnectLocked()
                    audioEngine.stopRecording()
                    transitionLocked(
                        VoiceSessionState.RECONNECTING,
                        "Switching to ${nextCandidate.removePrefix("models/")}…"
                    )
                    connectLocked(useTools = !prefs.v1MinimalVoiceMode, forcedModel = nextCandidate)
                }
                return
            }
        }

        synchronized(stateLock) {
            cancelPendingReconnectLocked()
            audioEngine.stopRecording()
            if (!userCancelled && classified.shouldRetry && reconnectAttempts < MAX_RECONNECT_ATTEMPTS) {
                reconnectAttempts++
                val delayMs = 1500L shl (reconnectAttempts - 1)
                transitionLocked(
                    VoiceSessionState.RECONNECTING,
                    "Reconnecting ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS) in ${delayMs / 1000.0}s…"
                )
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
            lastErrorMessage = classified.userMessage
            transitionLocked(VoiceSessionState.ERROR, classified.userMessage)
        }
        emitErrorOnce(classified.userMessage)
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
        private const val MAX_RECONNECT_ATTEMPTS = 3
    }
}
