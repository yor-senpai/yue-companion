package com.uacompanion.riko

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide Yue Runtime Coordinator shared between MainActivity and YueAgentForegroundService.
 * Enables background "Hey Yue" wake-word response ("Ji kya hua <Name>?"), background Gemini Live
 * command execution, unified CommandEngine history, and multi-turn Text Chat tool fallback.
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
    private var wakeTts: TextToSpeech? = null
    private val wakeTtsReady = AtomicBoolean(false)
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
                    memoryRepository.buildEnrichedSystemPrompt(prefs.systemPrompt, commandHistoryStore)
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
            initWakeTts()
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

        // Launch UI only if permitted / desired, while STILL running voice in background foreground service!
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

        speakQuickGreeting(greeting) {
            wakeFlowInProgress.set(false)
            mainHandler.post {
                if (prefs.apiKey.isNotBlank()) {
                    wakeWordEngine.pauseForLiveSession()
                    voiceSessionManager.startLiveSession()
                } else if (prefs.heyYueEnabled) {
                    wakeWordEngine.resumeAfterLiveSession()
                }
            }
        }
    }

    private fun initWakeTts() {
        try {
            wakeTts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    wakeTts?.let { tts ->
                        val hiIn = Locale("hi", "IN")
                        val res = tts.setLanguage(hiIn)
                        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts.language = Locale("en", "IN")
                        }
                        tts.setPitch(1.16f)
                        tts.setSpeechRate(1.06f)
                        wakeTtsReady.set(true)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun speakQuickGreeting(text: String, onComplete: () -> Unit) {
        val tts = wakeTts
        if (tts == null || !wakeTtsReady.get()) {
            mainHandler.postDelayed(onComplete, 250L)
            return
        }
        val utteranceId = "yue-wake-${System.currentTimeMillis()}"
        val completed = AtomicBoolean(false)
        val finishOnce = {
            if (completed.compareAndSet(false, true)) {
                onComplete()
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) finishOnce()
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == utteranceId) finishOnce()
            }
        })
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            // Safety timeout in case TTS engine never invokes onDone
            mainHandler.postDelayed(finishOnce, 2800L)
        } catch (_: Exception) {
            finishOnce()
        }
    }

    // ── VoiceSessionManager.Callback fanout + wake-word mic coordination ──

    override fun onStateChanged(state: VoiceSessionState, statusMessage: String?) {
        if (initialized && prefs.heyYueEnabled) {
            when (state) {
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
