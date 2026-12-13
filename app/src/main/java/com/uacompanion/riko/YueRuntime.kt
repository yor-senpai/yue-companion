package com.uacompanion.riko

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

/**
 * Process-wide Yue Runtime Coordinator shared between MainActivity and YueAgentForegroundService.
 * Coordinates "Hey Yue" wake-word response using Yue's configured Gemini voice (never robotic
 * Android system TTS), continuous Gemini Live voice sessions, and unified CommandEngine history.
 */
object YueRuntime : VoiceSessionManager.Callback {

    private val initLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var initialized = false

    private lateinit var appContext: Context
    lateinit var prefs: Prefs
        private set
    lateinit var memoryRepository: MemoryRepository
        private set
    lateinit var connectedAppsRepository: ConnectedAppsRepository
        private set
    lateinit var profileDataManager: ProfileDataManager
        private set
    lateinit var commandHistoryStore: CommandHistoryStore
        private set
    lateinit var screenContextProvider: ScreenContextProvider
        private set
    lateinit var executionVerifier: ExecutionVerifier
        private set
    lateinit var phoneAgentExecutor: PhoneAgentExecutor
        private set
    lateinit var commandEngine: CommandEngine
        private set
    lateinit var voiceSessionManager: VoiceSessionManager
        private set
    lateinit var wakeWordEngine: WakeWordEngine
        private set

    @Volatile
    var uiConfirmationHandler: ((summary: String) -> Boolean)? = null

    @Volatile
    var onWakeStateChanged: ((WakeWordState, String?) -> Unit)? = null

    @Volatile
    var onToolExecuted: ((canonicalName: String, summary: String) -> Unit)? = null

    private val listeners = CopyOnWriteArrayList<VoiceSessionManager.Callback>()
    private val wakeFlowInProgress = AtomicBoolean(false)

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            appContext = context.applicationContext
            prefs = Prefs(appContext)
            FirebaseBackend.ensureInitialized(appContext, prefs)
            memoryRepository = MemoryRepository(appContext, prefs)
            connectedAppsRepository = ConnectedAppsRepository(prefs)
            profileDataManager = ProfileDataManager(prefs)
            commandHistoryStore = CommandHistoryStore(prefs)
            screenContextProvider = ScreenContextProvider(appContext, prefs)
            executionVerifier = ExecutionVerifier(appContext, screenContextProvider)
            phoneAgentExecutor = PhoneAgentExecutor(
                context = appContext,
                prefs = prefs,
                memoryRepository = memoryRepository,
                connectedAppsRepository = connectedAppsRepository,
                commandHistoryStore = commandHistoryStore,
                profileDataManager = profileDataManager,
                confirmSensitiveAction = { summary ->
                    uiConfirmationHandler?.invoke(summary) ?: false
                }
            )
            commandEngine = CommandEngine(
                context = appContext,
                prefs = prefs,
                historyStore = commandHistoryStore,
                screenContextProvider = screenContextProvider,
                executionVerifier = executionVerifier,
                phoneAgentExecutor = phoneAgentExecutor
            )
            voiceSessionManager = VoiceSessionManager(
                context = appContext,
                prefs = prefs,
                buildSystemPrompt = {
                    memoryRepository.buildEnrichedSystemPrompt(
                        basePrompt = prefs.systemPrompt,
                        commandHistoryStore = commandHistoryStore
                    )
                },
                executeToolAsync = { _, name, args -> executeToolUnified(name, args) },
                callback = this
            )
            wakeWordEngine = WakeWordEngine(
                context = appContext,
                onWakeDetected = { phrase -> handleWakeWordDetected(phrase) },
                onStateChanged = { st, detail ->
                    mainHandler.post { onWakeStateChanged?.invoke(st, detail) }
                }
            )
            initialized = true
        }
    }

    fun addUiListener(listener: VoiceSessionManager.Callback) {
        listeners.addIfAbsent(listener)
    }

    fun removeUiListener(listener: VoiceSessionManager.Callback) {
        listeners.remove(listener)
    }

    fun resolveUserFirstName(): String {
        if (prefs.firstName.isNotBlank()) return prefs.firstName.trim()
        val fromMem = JarvisCommandHelper.extractUserDisplayName(memoryRepository.getAll(), null)
        return fromMem?.substringBefore(' ')?.trim().orEmpty()
    }

    fun buildWakeGreetingText(): String {
        val name = resolveUserFirstName()
        return if (name.isNotBlank()) "Ji, kya hua $name?" else "Ji, kya hua?"
    }

    fun executeToolUnified(name: String, args: JSONObject): String {
        val canonical = ToolRegistry.canonicalName(name)
        val out = when (canonical) {
            "save_memory" -> {
                val fact = args.optString("fact", "").trim()
                val cat = args.optString("category", "fact")
                if (fact.isNotBlank()) {
                    val saved = memoryRepository.addOrUpdate(cat, fact, "voice_tool")
                    "Memory saved (${saved.category}): ${saved.content}"
                } else {
                    "Ignored empty memory fact"
                }
            }
            "forget_memory" -> {
                val query = args.optString("query", "").trim()
                val removed = memoryRepository.forgetMatching(query)
                "Removed $removed memory entries"
            }
            else -> {
                val res = commandEngine.execute(canonical, args)
                prefs.lastAgentAction = res.badgeText
                res.toolResponse
            }
        }
        val uiMsg = when (canonical) {
            "save_memory", "forget_memory" -> out
            else -> "Yue Action · ${prefs.lastAgentAction}"
        }
        mainHandler.post { onToolExecuted?.invoke(canonical, uiMsg) }
        return out
    }

    fun speakWakeGreetingAndActivateLive(bringUiForward: Boolean = false) {
        handleWakeWordDetected("manual_test", bringUiForward)
    }

    private fun handleWakeWordDetected(phrase: String, bringUiForward: Boolean = true) {
        if (!wakeFlowInProgress.compareAndSet(false, true)) return
        val greeting = buildWakeGreetingText()
        prefs.appendActionLog("Hey Yue", "Wake triggered ($phrase) -> $greeting")

        if (bringUiForward) {
            try {
                val openIntent = Intent(appContext, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(EXTRA_WAKE_TRIGGERED, true)
                }
                appContext.startActivity(openIntent)
            } catch (_: Exception) {
            }
        }

        // Play crisp non-TTS glass chime ONLY if no cached Gemini voice clip exists yet;
        // Yue's actual spoken greeting comes consistently from her configured Gemini voice!
        Thread {
            try {
                playSoftWakeEarcon()
            } catch (_: Exception) {
            }
            mainHandler.post {
                wakeFlowInProgress.set(false)
                if (prefs.apiKey.isNotBlank()) {
                    wakeWordEngine.pauseForLiveSession()
                    voiceSessionManager.startLiveSessionFromWake(greeting)
                } else if (prefs.heyYueEnabled) {
                    wakeWordEngine.resumeAfterLiveSession()
                    onSessionError("Add Gemini API Key in Profile so Yue can answer in her voice.")
                }
            }
        }.start()
    }

    /**
     * Plays a subtle 140ms harmonic chime (never robotic Android system TTS) to acknowledge
     * offline wake trigger instantaneously while Gemini Live connects.
     */
    private fun playSoftWakeEarcon() {
        val sampleRate = 24000
        val totalSamples = (sampleRate * 0.14).toInt()
        val pcm = ByteArray(totalSamples * 2)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            val env = exp(-t * 16.0) * if (i < 120) i / 120.0 else 1.0
            val freq = if (i < totalSamples / 2) 587.33 else 880.0
            val v = (sin(2.0 * PI * freq * t) * 0.18 + sin(2.0 * PI * freq * 2.0 * t) * 0.05) * env
            val s = (v * 32767.0).toInt().coerceIn(-32767, 32767)
            pcm[i * 2] = (s and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(pcm.size)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track.play()
        try {
            Thread.sleep(160L)
        } catch (_: InterruptedException) {
        }
        try {
            track.stop()
            track.release()
        } catch (_: Exception) {
        }
    }

    // ── VoiceSessionManager.Callback fanout + wake-word mic coordination ──

    override fun onStateChanged(state: VoiceSessionState, statusMessage: String?) {
        if (initialized && prefs.heyYueEnabled) {
            when (state) {
                VoiceSessionState.WAKE_WORD_DETECTED,
                VoiceSessionState.CONNECTING,
                VoiceSessionState.CONNECTED,
                VoiceSessionState.LISTENING,
                VoiceSessionState.USER_SPEAKING,
                VoiceSessionState.PROCESSING,
                VoiceSessionState.YUE_SPEAKING -> {
                    if (!voiceSessionManager.isMicMuted()) {
                        wakeWordEngine.pauseForLiveSession()
                    }
                }
                VoiceSessionState.IDLE,
                VoiceSessionState.ERROR -> {
                    if (!wakeFlowInProgress.get()) {
                        wakeWordEngine.resumeAfterLiveSession()
                    }
                }
                else -> Unit
            }
        }
        for (l in listeners) l.onStateChanged(state, statusMessage)
    }

    override fun onLipSyncFrame(frame: LipSyncFrame) {
        for (l in listeners) l.onLipSyncFrame(frame)
    }

    override fun onMicInputLevel(level: Float) {
        for (l in listeners) l.onMicInputLevel(level)
    }

    override fun onEmotionChanged(emotion: YueEmotion) {
        for (l in listeners) l.onEmotionChanged(emotion)
    }

    override fun onInputTranscript(text: String) {
        for (l in listeners) l.onInputTranscript(text)
    }

    override fun onOutputTranscript(text: String) {
        for (l in listeners) l.onOutputTranscript(text)
    }

    override fun onTurnComplete() {
        for (l in listeners) l.onTurnComplete()
    }

    override fun onInterrupted() {
        for (l in listeners) l.onInterrupted()
    }

    override fun onSessionError(message: String) {
        for (l in listeners) l.onSessionError(message)
    }

    const val EXTRA_WAKE_TRIGGERED = "extra_wake_triggered"
}
