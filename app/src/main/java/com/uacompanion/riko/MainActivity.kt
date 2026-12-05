package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.material.switchmaterial.SwitchMaterial
import com.uacompanion.riko.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), GeminiLiveClient.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var memoryRepository: MemoryRepository
    private lateinit var connectedAppsRepository: ConnectedAppsRepository
    private lateinit var phoneAgentExecutor: PhoneAgentExecutor
    private lateinit var liveClient: GeminiLiveClient
    private lateinit var audioEngine: AudioEngine

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var isMicActive = false
    private var isTranscriptVisible = true
    private var isSpeaking = false
    private var isConnecting = false
    private val transcriptBuffer = StringBuilder()
    private val currentUserTurn = StringBuilder()
    private val currentYueTurn = StringBuilder()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isActivityPaused = AtomicBoolean(false)
    private val orbLevelDispatchPending = AtomicBoolean(false)

    @Volatile
    private var pendingVoiceLevel: Float = 0f

    private var settingsRefreshHook: (() -> Unit)? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleOrConnectMic()
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission is needed to talk to Yue Jarvis",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val folderPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri != null) onMemoryFolderSelected(uri)
        }

    private val googleServicesPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importGoogleServicesConfig(uri)
        }

    private val gmailAuthLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                try {
                    val authRes = Identity.getAuthorizationClient(this)
                        .getAuthorizationResultFromIntent(result.data)
                    val token = authRes.accessToken.orEmpty()
                    if (token.isNotBlank()) {
                        prefs.gmailAccessToken = token
                        refreshJarvisGreetingAndHud()
                        settingsRefreshHook?.invoke()
                        Toast.makeText(this, "Gmail Inbox connected!", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(this, "Gmail consent error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        installCrashRecorder()
        FirebaseBackend.ensureInitialized(this, prefs)

        memoryRepository = MemoryRepository(this, prefs)
        connectedAppsRepository = ConnectedAppsRepository(prefs)
        phoneAgentExecutor = PhoneAgentExecutor(this, prefs, memoryRepository, connectedAppsRepository)

        if (FirebaseBackend.currentUser(this, prefs) != null) {
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread {
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                }
            }
        }

        liveClient = GeminiLiveClient(this)
        audioEngine = AudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level -> dispatchOrbLevelCoalesced(level) },
            onSpeakingChanged = { speaking ->
                mainHandler.post {
                    isSpeaking = speaking
                    refreshStatusUi()
                }
            },
            onMicLevel = { level -> dispatchOrbLevelCoalesced(level) },
            onMicError = { err ->
                mainHandler.post {
                    isMicActive = false
                    refreshStatusUi()
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                }
            }
        )

        setupControls()
        refreshJarvisGreetingAndHud()
        refreshAgentModeCards()
        refreshStatusUi()

        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
        } else if (!memoryRepository.isMemoryConfigured() && !prefs.memorySetupDismissed) {
            mainHandler.postDelayed({ showMemorySetupDialog() }, 550L)
        }
    }

    private fun installCrashRecorder() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                prefs.recordCrashReport(
                    "Android/${thread.name}",
                    throwable.message ?: throwable.javaClass.simpleName
                )
            } catch (_: Exception) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun dispatchOrbLevelCoalesced(level: Float) {
        pendingVoiceLevel = level
        if (isActivityPaused.get()) return
        if (orbLevelDispatchPending.compareAndSet(false, true)) {
            mainHandler.post {
                orbLevelDispatchPending.set(false)
                if (!isActivityPaused.get()) {
                    binding.jarvisOrbView.setVoiceLevel(pendingVoiceLevel)
                }
            }
        }
    }

    private fun refreshJarvisGreetingAndHud() {
        val user = FirebaseBackend.currentUser(this, prefs)
        val displayName = JarvisCommandHelper.extractUserDisplayName(
            memories = memoryRepository.getAll(),
            accountDisplayName = user?.displayName
        )
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        binding.tvGreeting.text = JarvisCommandHelper.greetingForHour(hour, displayName)

        val memCount = memoryRepository.getAll().size
        val accountPart = if (user != null) "Cloud Synced" else "Local Brain"
        binding.tvJarvisSubtitle.text = "Yue Jarvis OS • $accountPart • $memCount Memories"
        binding.hudMetaText.text = "${prefs.agentMode.title} • ${prefs.lastAgentAction}"
    }

    private fun refreshAgentModeCards() {
        val mode = prefs.agentMode
        val cardMap = mapOf(
            JarvisAgentMode.ASSISTANT to binding.cardModeAssistant,
            JarvisAgentMode.PHONE_CONTROL to binding.cardModePhone,
            JarvisAgentMode.RESEARCH to binding.cardModeResearch,
            JarvisAgentMode.PRODUCTIVITY to binding.cardModeProductivity,
            JarvisAgentMode.COPYWRITER to binding.cardModeCopywriter
        )
        for ((m, card) in cardMap) {
            card.setBackgroundResource(
                if (m == mode) R.drawable.bg_quality_card_selected else R.drawable.bg_quality_card
            )
        }
        binding.hudMetaText.text = "${mode.title} • ${prefs.lastAgentAction}"
    }

    private fun selectAgentMode(mode: JarvisAgentMode) {
        prefs.agentMode = mode
        refreshAgentModeCards()
        val orbNode = when (mode) {
            JarvisAgentMode.PHONE_CONTROL -> "APPS"
            JarvisAgentMode.RESEARCH -> "WEB"
            JarvisAgentMode.PRODUCTIVITY -> "NOTES"
            JarvisAgentMode.COPYWRITER -> "COMM"
            JarvisAgentMode.ASSISTANT -> "BRAIN"
        }
        binding.jarvisOrbView.pulseNode(orbNode)
        Toast.makeText(this, "${mode.title} activated", Toast.LENGTH_SHORT).show()
    }

    private fun onMemoryFolderSelected(uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
            val label = DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: "Selected Folder"
            prefs.localMemoryFolderUri = uri.toString()
            prefs.localMemoryFolderLabel = label
            prefs.memorySetupDismissed = true
            memoryRepository.syncWithCloudAndFolder { status ->
                runOnUiThread {
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this, "Yue folder linked: $label ($status)", Toast.LENGTH_LONG).show()
                }
            }
            settingsRefreshHook?.invoke()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not access selected folder: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importGoogleServicesConfig(uri: Uri) {
        try {
            val rawJson = contentResolver.openInputStream(uri)?.use {
                it.bufferedReader().readText()
            } ?: throw IllegalStateException("Unable to read selected JSON file")

            val parsed = FirebaseBackend.parseGoogleServicesJson(rawJson, packageName)
                ?: throw IllegalStateException("Invalid google-services.json format")

            prefs.firebaseConfigJson = rawJson
            if (parsed.webClientId.isNotBlank()) {
                prefs.firebaseWebClientId = parsed.webClientId
            }

            val ok = FirebaseBackend.ensureInitialized(this, prefs)
            refreshJarvisGreetingAndHud()
            settingsRefreshHook?.invoke()
            if (ok) {
                Toast.makeText(
                    this,
                    "Linked Firebase project: ${parsed.projectId}",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                Toast.makeText(this, "Firebase init failed for ${parsed.projectId}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Firebase config error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showMemorySetupDialog() {
        val firebaseReady = FirebaseBackend.isConfigured(this, prefs)
        val folderMsg = if (memoryRepository.isLocalFolderConfigured()) {
            "Local Folder: ${prefs.localMemoryFolderLabel}"
        } else {
            "Local Folder: Not selected"
        }
        val msg = buildString {
            appendLine("Set up where Yue Jarvis stores your name, how you work, notes, and long-term memories:")
            appendLine()
            appendLine("1. Google / Firebase Account — syncs Brain & Notes to Cloud Firestore.")
            appendLine("2. Local Memory & Notes Folder (like AntiGem) — writes readable Markdown files to a folder you choose.")
            appendLine()
            append("Current: Firebase ${if (firebaseReady) "Linked" else "Not linked"} • $folderMsg")
        }

        AlertDialog.Builder(this)
            .setTitle("Setup Yue's Brain & Folder")
            .setMessage(msg)
            .setPositiveButton("Select Folder") { _, _ ->
                folderPickerLauncher.launch(null)
            }
            .setNeutralButton(if (firebaseReady) "Google Sign-In" else "Link google-services.json") { _, _ ->
                if (firebaseReady) {
                    launchGoogleSignInFlow()
                } else {
                    googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*"))
                }
            }
            .setNegativeButton("Later") { _, _ ->
                prefs.memorySetupDismissed = true
            }
            .show()
    }

    private fun launchGoogleSignInFlow() {
        if (!FirebaseBackend.isConfigured(this, prefs)) {
            AlertDialog.Builder(this)
                .setTitle("Link Firebase First")
                .setMessage(
                    "To use Google Sign-In & Cloud Firestore storage, select your Firebase google-services.json file (with Google auth & Android SHA-1 enabled)."
                )
                .setPositiveButton("Pick google-services.json") { _, _ ->
                    googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*"))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        Toast.makeText(this, "Opening Google Sign-In…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            val result = FirebaseBackend.signInWithGoogle(this@MainActivity, prefs)
            if (result.isSuccess) {
                val user = result.getOrNull()
                val label = user?.displayName?.ifBlank { user.email } ?: "Account"
                if (!user?.displayName.isNullOrBlank()) {
                    memoryRepository.addOrUpdate("identity", "User's name is ${user?.displayName}", "google_auth")
                }
                memoryRepository.syncWithCloudAndFolder {
                    runOnUiThread {
                        refreshJarvisGreetingAndHud()
                        settingsRefreshHook?.invoke()
                    }
                }
                Toast.makeText(this@MainActivity, "Signed in as $label", Toast.LENGTH_LONG).show()
                refreshJarvisGreetingAndHud()
                settingsRefreshHook?.invoke()
            } else {
                val err = result.exceptionOrNull()?.message ?: "Sign-in cancelled"
                Toast.makeText(this@MainActivity, "Google Sign-In: $err", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showEmailAuthDialog() {
        if (!FirebaseBackend.isConfigured(this, prefs)) {
            Toast.makeText(
                this,
                "Link google-services.json first to use Firebase Email Auth",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(this).apply { hint = "Your Name (for Sign Up)" }
        val etEmail = EditText(this).apply {
            hint = "Email address"
            inputType = InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val etPass = EditText(this).apply {
            hint = "Password (6+ chars)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(etName)
        container.addView(etEmail)
        container.addView(etPass)

        AlertDialog.Builder(this)
            .setTitle("Yue Account (Firebase Auth)")
            .setView(container)
            .setPositiveButton("Sign In") { _, _ ->
                val email = etEmail.text.toString()
                val pass = etPass.text.toString()
                if (email.isBlank() || pass.length < 6) {
                    Toast.makeText(this, "Enter valid email and 6+ char password", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                uiScope.launch {
                    val res = FirebaseBackend.signInWithEmail(this@MainActivity, prefs, email, pass)
                    if (res.isSuccess) {
                        memoryRepository.syncWithCloudAndFolder {
                            runOnUiThread {
                                refreshJarvisGreetingAndHud()
                                settingsRefreshHook?.invoke()
                            }
                        }
                        Toast.makeText(this@MainActivity, "Signed in to Yue Cloud", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Login failed: ${res.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNeutralButton("Create Account") { _, _ ->
                val name = etName.text.toString()
                val email = etEmail.text.toString()
                val pass = etPass.text.toString()
                if (email.isBlank() || pass.length < 6) {
                    Toast.makeText(this, "Enter valid email and 6+ char password", Toast.LENGTH_SHORT).show()
                    return@setNeutralButton
                }
                uiScope.launch {
                    val res = FirebaseBackend.signUpWithEmail(this@MainActivity, prefs, email, pass, name)
                    if (res.isSuccess) {
                        if (name.isNotBlank()) {
                            memoryRepository.addOrUpdate("identity", "User's name is ${name.trim()}", "signup")
                        }
                        memoryRepository.syncWithCloudAndFolder {
                            runOnUiThread {
                                refreshJarvisGreetingAndHud()
                                settingsRefreshHook?.invoke()
                            }
                        }
                        Toast.makeText(this@MainActivity, "Account created & linked!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(
                            this@MainActivity,
                            "Sign up failed: ${res.exceptionOrNull()?.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showMemoryBrainDialog() {
        val list = memoryRepository.getAll()
        val body = if (list.isEmpty()) {
            "No saved memories yet.\n\nTalk to Yue (\"My name is ...\", \"I work on Android apps...\", \"Remember that ...\") or tap + Add Memory below."
        } else {
            list.joinToString("\n\n") { m ->
                "[${m.category.uppercase(Locale.US)}] (${m.source})\n${m.content}"
            }
        }

        val tv = TextView(this).apply {
            text = body
            setPadding(48, 28, 48, 20)
            textSize = 13f
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }

        AlertDialog.Builder(this)
            .setTitle("Yue Brain (${list.size} Memories)")
            .setView(scroll)
            .setPositiveButton("+ Add Memory") { _, _ -> showAddManualMemoryDialog() }
            .setNeutralButton("Clear All") { _, _ ->
                memoryRepository.clearAll()
                refreshJarvisGreetingAndHud()
                settingsRefreshHook?.invoke()
                Toast.makeText(this, "Cleared Yue brain memories", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showAddManualMemoryDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val spCat = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("identity", "work", "preference", "fact")
            )
        }
        val etFact = EditText(this).apply {
            hint = "e.g. My name is Rohan / I work with Kotlin & AI"
        }
        box.addView(spCat)
        box.addView(etFact)

        AlertDialog.Builder(this)
            .setTitle("Teach Yue Something")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val txt = etFact.text.toString().trim()
                if (txt.isNotEmpty()) {
                    memoryRepository.addOrUpdate(spCat.selectedItem.toString(), txt, "manual")
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this, "Saved to Yue brain!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnSettings.setOnClickListener { showSettingsDialog(firstRun = false) }
        binding.btnConnectApps.setOnClickListener { showConnectAppsDialog() }
        binding.btnOpenBrain.setOnClickListener {
            if (memoryRepository.isMemoryConfigured()) {
                showMemoryBrainDialog()
            } else {
                showMemorySetupDialog()
            }
        }

        binding.btnToggleChat.setOnClickListener {
            isTranscriptVisible = !isTranscriptVisible
            binding.transcriptScroll.visibility = if (isTranscriptVisible) View.VISIBLE else View.GONE
        }

        binding.statusPill.setOnClickListener {
            if (liveClient.isReady) {
                disconnectLive()
            } else {
                connectLiveIfReady(startMic = false)
            }
        }

        binding.cardModeAssistant.setOnClickListener { selectAgentMode(JarvisAgentMode.ASSISTANT) }
        binding.cardModePhone.setOnClickListener { selectAgentMode(JarvisAgentMode.PHONE_CONTROL) }
        binding.cardModeResearch.setOnClickListener { selectAgentMode(JarvisAgentMode.RESEARCH) }
        binding.cardModeProductivity.setOnClickListener { selectAgentMode(JarvisAgentMode.PRODUCTIVITY) }
        binding.cardModeCopywriter.setOnClickListener { selectAgentMode(JarvisAgentMode.COPYWRITER) }

        binding.btnSend.setOnClickListener { sendTypedMessage() }
        binding.inputMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedMessage()
                true
            } else {
                false
            }
        }

        binding.btnMic.setOnClickListener {
            if (!prefs.pushToTalk) {
                requestMicAndToggle()
            }
        }

        binding.btnMic.setOnTouchListener { _, event ->
            if (!prefs.pushToTalk) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (hasMicPermission()) {
                        startPushToTalk()
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopPushToTalk()
                    true
                }

                else -> false
            }
        }
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMicAndToggle() {
        if (!hasMicPermission()) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        toggleOrConnectMic()
    }

    private fun toggleOrConnectMic() {
        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
            return
        }
        if (isConnecting || liveClient.isConnectingNow) {
            Toast.makeText(this, "Connecting to Yue Live…", Toast.LENGTH_SHORT).show()
            return
        }
        if (!liveClient.isReady) {
            isMicActive = true
            connectLiveIfReady(startMic = true)
            return
        }
        if (isMicActive) {
            isMicActive = false
            audioEngine.stopRecording()
            liveClient.sendAudioStreamEnd()
        } else {
            if (audioEngine.startRecording()) {
                isMicActive = true
            } else {
                Toast.makeText(this, "Unable to open microphone", Toast.LENGTH_SHORT).show()
            }
        }
        refreshStatusUi()
    }

    private fun startPushToTalk() {
        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
            return
        }
        if (isConnecting || liveClient.isConnectingNow) {
            Toast.makeText(this, "Connecting to Yue Live…", Toast.LENGTH_SHORT).show()
            return
        }
        if (!liveClient.isReady) {
            isMicActive = true
            connectLiveIfReady(startMic = true)
            return
        }
        if (audioEngine.startRecording()) {
            isMicActive = true
            refreshStatusUi()
        }
    }

    private fun stopPushToTalk() {
        if (!isMicActive) return
        isMicActive = false
        audioEngine.stopRecording()
        liveClient.sendAudioStreamEnd()
        refreshStatusUi()
    }

    private fun connectLiveIfReady(startMic: Boolean) {
        val key = prefs.apiKey
        if (key.isBlank()) {
            showSettingsDialog(firstRun = true)
            return
        }
        isMicActive = startMic
        isConnecting = true
        binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.CONNECTING)
        setStatus(getString(R.string.status_connecting), R.color.accent_purple)
        audioEngine.startPlayback()
        val enrichedPrompt = memoryRepository.buildEnrichedSystemPrompt(prefs.systemPrompt)
        liveClient.connect(key, prefs.model, prefs.voice, enrichedPrompt)
        settingsRefreshHook?.invoke()
    }

    private fun disconnectLive() {
        isMicActive = false
        isConnecting = false
        audioEngine.stopRecording()
        audioEngine.stopPlayback()
        liveClient.disconnect()
        refreshStatusUi()
        settingsRefreshHook?.invoke()
    }

    private fun sendTypedMessage() {
        val text = binding.inputMessage.text.toString().trim()
        if (text.isEmpty()) return
        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
            return
        }
        binding.inputMessage.setText("")
        appendLine("You: $text")
        val autoSaved = memoryRepository.ingestUserUtterance(text, "text")
        if (autoSaved.isNotEmpty()) {
            appendLine("[Brain saved: ${autoSaved.joinToString { it.content }}]")
            refreshJarvisGreetingAndHud()
        }
        if (!liveClient.isReady) {
            connectLiveIfReady(startMic = false)
            binding.root.postDelayed({ liveClient.sendTextMessage(text) }, 900L)
        } else {
            liveClient.sendTextMessage(text)
        }
    }

    private fun showSettingsDialog(firstRun: Boolean) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_settings, null)

        val tvAccountStatus = dialogView.findViewById<TextView>(R.id.tvAccountStatus)
        val tvFirebaseStatus = dialogView.findViewById<TextView>(R.id.tvFirebaseStatus)
        val tvMemoryFolderStatus = dialogView.findViewById<TextView>(R.id.tvMemoryFolderStatus)
        val tvMemoryStats = dialogView.findViewById<TextView>(R.id.tvMemoryStats)
        val btnGoogleSignIn = dialogView.findViewById<Button>(R.id.btnGoogleSignIn)
        val btnEmailAuth = dialogView.findViewById<Button>(R.id.btnEmailAuth)
        val btnImportGoogleServices = dialogView.findViewById<Button>(R.id.btnImportGoogleServices)
        val btnSelectMemoryFolder = dialogView.findViewById<Button>(R.id.btnSelectMemoryFolder)
        val btnViewMemories = dialogView.findViewById<Button>(R.id.btnViewMemories)
        val btnSyncMemoryNow = dialogView.findViewById<Button>(R.id.btnSyncMemoryNow)
        val btnBackupBrainCloud = dialogView.findViewById<Button>(R.id.btnBackupBrainCloud)
        val btnSignOut = dialogView.findViewById<Button>(R.id.btnSignOut)
        val tvSigningSha1 = dialogView.findViewById<TextView>(R.id.tvSigningSha1)

        val etApiKey = dialogView.findViewById<EditText>(R.id.etApiKey)
        val spModel = dialogView.findViewById<Spinner>(R.id.spModel)
        val etSystemPrompt = dialogView.findViewById<EditText>(R.id.etSystemPrompt)
        val btnResetPrompt = dialogView.findViewById<Button>(R.id.btnResetPrompt)
        val spVoice = dialogView.findViewById<Spinner>(R.id.spVoice)
        val swPushToTalk = dialogView.findViewById<SwitchMaterial>(R.id.swPushToTalk)
        val tvAudioPipelineStatus = dialogView.findViewById<TextView>(R.id.tvAudioPipelineStatus)

        val btnOpenConnectApps = dialogView.findViewById<Button>(R.id.btnOpenConnectApps)
        val btnInspectPhoneApps = dialogView.findViewById<Button>(R.id.btnInspectPhoneApps)
        val tvDiagnostics = dialogView.findViewById<TextView>(R.id.tvDiagnostics)
        val btnRefreshDiagnostics = dialogView.findViewById<Button>(R.id.btnRefreshDiagnostics)
        val btnClearCrashes = dialogView.findViewById<Button>(R.id.btnClearCrashes)

        etApiKey.setText(prefs.apiKey)
        etSystemPrompt.setText(prefs.systemPrompt)
        swPushToTalk.isChecked = prefs.pushToTalk

        val models = listOf(
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
            "models/gemini-2.0-flash-live-001"
        )
        spModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models)
        val modelIndex = models.indexOf(prefs.model).coerceAtLeast(0)
        spModel.setSelection(modelIndex)

        val voices = listOf("Aoede", "Kore", "Puck", "Charon", "Fenrir")
        spVoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, voices)
        val voiceIndex = voices.indexOf(prefs.voice).coerceAtLeast(0)
        spVoice.setSelection(voiceIndex)

        fun updateAccountAndBrainStatus() {
            val user = FirebaseBackend.currentUser(this, prefs)
            tvAccountStatus.text = if (user != null) {
                "Account: ${user.displayName ?: "Signed in"} (${user.email ?: user.uid})"
            } else {
                "Account: Not signed in"
            }
            val fbReady = FirebaseBackend.isConfigured(this, prefs)
            tvFirebaseStatus.text = if (fbReady) {
                val parsed = FirebaseBackend.parseGoogleServicesJson(prefs.firebaseConfigJson, packageName)
                "Firebase Backend: Linked (${parsed?.projectId ?: "google-services"})"
            } else {
                "Firebase Backend: Not linked (pick google-services.json)"
            }
            tvMemoryFolderStatus.text = if (memoryRepository.isLocalFolderConfigured()) {
                "Local Notes/Memory Folder: ${prefs.localMemoryFolderLabel} (Markdown)"
            } else {
                "Local Notes/Memory Folder: Not selected (tap Select Memory Folder)"
            }
            tvMemoryStats.text = "Brain Memories: ${memoryRepository.getAll().size} • Sync: ${prefs.lastCloudSyncStatus}"
            btnSignOut.visibility = if (user != null) View.VISIBLE else View.GONE
            tvSigningSha1.text = "App SHA-1: ${FirebaseBackend.getAppSigningSha1(this)}"
        }

        fun refreshTelemetryViews() {
            val diag = audioEngine.getDiagnostics()
            tvAudioPipelineStatus.text =
                "In: ${diag.inputSampleRateHz}Hz (${diag.activeMicSource}, ${diag.micChunksSent} pkts) • Out: ${diag.outputSampleRateHz}Hz • Q: ${diag.queueDepth}"

            val userEmail = FirebaseBackend.currentUser(this, prefs)?.email ?: "Guest"
            val accState = if (YueAccessibilityService.isEnabled(this)) "ON" else "OFF"
            val notifState = if (YueNotificationListener.isEnabled(this)) "ON" else "OFF"
            val gmailState = if (prefs.gmailAccessToken.isNotBlank()) "Linked" else "Unlinked"
            tvDiagnostics.text = buildString {
                appendLine("=== YUE JARVIS CORE TELEMETRY ===")
                appendLine("Live Socket : ${liveClient.lastWsStatus}")
                appendLine("Orb Renderer: ${binding.jarvisOrbView.currentFps} FPS (Native Canvas)")
                appendLine("Active Agent: ${prefs.agentMode.title} | Account: $userEmail")
                appendLine("Phone Hooks : Acc=$accState | Notif=$notifState | Gmail=$gmailState")
                appendLine("Last Action : ${prefs.lastAgentAction}")
                appendLine("Brain Count : ${memoryRepository.getAll().size} entries")
                appendLine("=== AUDIO ENGINE DIAGNOSTICS ===")
                appendLine("Mic Source  : ${diag.activeMicSource} | Mic Pkts Sent: ${diag.micChunksSent}")
                appendLine("Chunks In   : ${diag.chunksReceived} (${diag.bytesReceived} bytes)")
                appendLine("Queue Depth : ${diag.queueDepth} (${diag.queuedBytes} bytes) | Drop: ${diag.queueOverflows}")
                appendLine("Bytes Out   : ${diag.bytesWritten} | Partial: ${diag.partialWrites}")
                appendLine("Turns Done  : ${diag.turnCompletions} | Interrupts: ${diag.playbackInterruptions} | Err: ${diag.audioTrackErrors}")
                appendLine("=== CRASH REPORTS (LAST 5) ===")
                append(prefs.getCrashReports())
            }
        }

        updateAccountAndBrainStatus()
        refreshTelemetryViews()
        settingsRefreshHook = {
            updateAccountAndBrainStatus()
            refreshTelemetryViews()
        }

        btnGoogleSignIn.setOnClickListener { launchGoogleSignInFlow() }
        btnEmailAuth.setOnClickListener { showEmailAuthDialog() }
        btnImportGoogleServices.setOnClickListener {
            googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*"))
        }
        btnSelectMemoryFolder.setOnClickListener {
            folderPickerLauncher.launch(null)
        }
        btnViewMemories.setOnClickListener { showMemoryBrainDialog() }
        btnSyncMemoryNow.setOnClickListener {
            Toast.makeText(this, "Syncing Brain & Folder…", Toast.LENGTH_SHORT).show()
            memoryRepository.syncWithCloudAndFolder { status ->
                runOnUiThread {
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this, "Sync done: $status", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnBackupBrainCloud.setOnClickListener {
            val user = FirebaseBackend.currentUser(this, prefs)
            if (user == null) {
                Toast.makeText(this, "Sign in with Google or Email first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val accountLabel = user.displayName?.ifBlank { user.email } ?: user.email ?: ""
            val md = MemoryBrainHelper.toMarkdown(memoryRepository.getAll(), accountLabel)
            uiScope.launch {
                val res = FirebaseBackend.uploadMemoryMarkdownToStorage(this@MainActivity, prefs, md)
                Toast.makeText(
                    this@MainActivity,
                    if (res.isSuccess) "Backed up yue_memory.md to Firebase Storage"
                    else "Backup failed: ${res.exceptionOrNull()?.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        btnSignOut.setOnClickListener {
            FirebaseBackend.signOut(this, prefs)
            refreshJarvisGreetingAndHud()
            updateAccountAndBrainStatus()
            Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
        }

        btnResetPrompt.setOnClickListener {
            prefs.resetSystemPromptToDefault()
            etSystemPrompt.setText(prefs.systemPrompt)
            Toast.makeText(this, "Restored default Yue Jarvis prompt", Toast.LENGTH_SHORT).show()
        }

        btnOpenConnectApps.setOnClickListener { showConnectAppsDialog() }

        btnInspectPhoneApps.setOnClickListener {
            val count = phoneAgentExecutor.countLauncherApps()
            val status = phoneAgentExecutor.executeTool("get_device_status", JSONObject())
            prefs.lastAgentAction = status.badgeText
            refreshJarvisGreetingAndHud()
            refreshTelemetryViews()
            Toast.makeText(
                this,
                "Jarvis sees $count apps • ${status.badgeText}",
                Toast.LENGTH_LONG
            ).show()
        }

        btnRefreshDiagnostics.setOnClickListener {
            updateAccountAndBrainStatus()
            refreshTelemetryViews()
        }
        btnClearCrashes.setOnClickListener {
            prefs.clearCrashReports()
            refreshTelemetryViews()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (firstRun) "Welcome to Yue Jarvis" else "Yue Jarvis Settings")
            .setView(dialogView)
            .setCancelable(!firstRun)
            .setPositiveButton("Save") { _, _ ->
                prefs.apiKey = etApiKey.text.toString()
                prefs.model = spModel.selectedItem.toString()
                prefs.voice = spVoice.selectedItem.toString()
                prefs.systemPrompt = etSystemPrompt.text.toString().ifBlank {
                    Prefs.DEFAULT_SYSTEM_PROMPT
                }
                prefs.pushToTalk = swPushToTalk.isChecked
                refreshJarvisGreetingAndHud()
                Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .apply {
                if (!firstRun) {
                    setNegativeButton("Close", null)
                }
            }
            .create()

        dialog.setOnDismissListener { settingsRefreshHook = null }
        dialog.show()
    }

    private fun refreshStatusUi() {
        when {
            isConnecting -> {
                binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.CONNECTING)
                setStatus(getString(R.string.status_connecting), R.color.accent_purple)
            }

            !liveClient.isReady -> {
                binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.IDLE)
                binding.jarvisOrbView.setVoiceLevel(0f)
                setStatus(getString(R.string.status_disconnected), R.color.text_secondary)
                binding.btnMic.setImageResource(R.drawable.ic_mic_off)
                binding.btnMic.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_pink))
            }

            isSpeaking -> {
                binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.SPEAKING)
                setStatus(getString(R.string.status_speaking), R.color.accent_pink)
                binding.btnMic.setImageResource(if (isMicActive) R.drawable.ic_mic else R.drawable.ic_mic_off)
                binding.btnMic.backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this,
                        if (isMicActive) R.color.accent_green else R.color.accent_purple
                    )
                )
            }

            isMicActive -> {
                binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.LISTENING)
                setStatus(getString(R.string.status_ready), R.color.accent_green)
                binding.btnMic.setImageResource(R.drawable.ic_mic)
                binding.btnMic.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green))
            }

            else -> {
                binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.IDLE)
                binding.jarvisOrbView.setVoiceLevel(0f)
                setStatus(getString(R.string.status_muted), R.color.accent_purple)
                binding.btnMic.setImageResource(R.drawable.ic_mic_off)
                binding.btnMic.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_purple))
            }
        }
        settingsRefreshHook?.invoke()
    }

    private fun setStatus(text: String, dotColorRes: Int) {
        binding.statusText.text = text
        binding.statusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColorRes))
    }

    private fun appendLine(line: String) {
        if (transcriptBuffer.length > 4000) {
            transcriptBuffer.delete(0, transcriptBuffer.length - 2500)
        }
        if (transcriptBuffer.isNotEmpty()) transcriptBuffer.append('\n')
        transcriptBuffer.append(line)
        renderTranscript()
    }

    private fun renderTranscript() {
        val display = buildString {
            append(transcriptBuffer)
            if (currentUserTurn.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("You: ").append(currentUserTurn)
            }
            if (currentYueTurn.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("Yue: ").append(currentYueTurn)
            }
        }
        binding.transcriptText.text = display.ifBlank {
            "Tap the Mic button to talk with Yue Jarvis, or command below."
        }
        binding.transcriptScroll.post {
            binding.transcriptScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun showConnectAppsDialog() {
        val accOn = YueAccessibilityService.isEnabled(this)
        val notifOn = YueNotificationListener.isEnabled(this)
        val gmailLinked = prefs.gmailAccessToken.isNotBlank()
        val connectors = connectedAppsRepository.getAll()

        val summary = buildString {
            appendLine("Connect Android permissions & external apps so Yue works like Jarvis / Hermes:")
            appendLine()
            appendLine("1. Screen Control Agent (Accessibility): ${if (accOn) "ENABLED" else "OFF"}")
            appendLine("   -> Lets Yue go inside WhatsApp/YouTube/Gmail, inspect screen, tap buttons, type & scroll.")
            appendLine()
            appendLine("2. Notification & Email Alert Reader: ${if (notifOn) "ENABLED" else "OFF"}")
            appendLine("   -> Lets Yue read incoming Gmail, WhatsApp, Telegram & SMS alerts.")
            appendLine()
            appendLine("3. Gmail Inbox API (OAuth): ${if (gmailLinked) "CONNECTED" else "NOT LINKED"}")
            appendLine("   -> Read & send Gmail directly by voice (requires Google Sign-In/OAuth client in Firebase project).")
            appendLine()
            append("4. External App Webhooks (n8n / Hermes / Slack): ${connectors.size} connected")
        }

        val options = arrayOf(
            if (accOn) "Accessibility Agent (Active - Open Settings)" else "Enable Accessibility Screen Agent",
            if (notifOn) "Notification Reader (Active - Open Settings)" else "Enable Notification & Email Reader",
            if (gmailLinked) "Refresh Gmail Inbox Permission" else "Connect Gmail Inbox (OAuth)",
            "+ Add External App / Webhook (n8n / Hermes)",
            "Manage Connected Webhooks (${connectors.size})"
        )

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        container.addView(
            TextView(this).apply {
                text = summary
                textSize = 12f
                setPadding(0, 0, 0, 16)
            }
        )
        for ((idx, label) in options.withIndex()) {
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener {
                    when (idx) {
                        0 -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        1 -> startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        2 -> authorizeGmailInbox()
                        3 -> showAddConnectorDialog()
                        4 -> showManageConnectorsDialog()
                    }
                }
            }
            container.addView(btn)
        }

        val scroll = android.widget.ScrollView(this).apply { addView(container) }
        AlertDialog.Builder(this)
            .setTitle("Yue Jarvis • Connect Apps")
            .setView(scroll)
            .setPositiveButton("Done") { _, _ -> refreshJarvisGreetingAndHud() }
            .show()
    }

    private fun authorizeGmailInbox() {
        Toast.makeText(this, "Requesting Gmail permission…", Toast.LENGTH_SHORT).show()
        uiScope.launch {
            when (val res = GmailApiClient.authorizeOrRefresh(this@MainActivity, prefs)) {
                is GmailAuthOutcome.Authorized -> {
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this@MainActivity, "Gmail Inbox authorized!", Toast.LENGTH_LONG).show()
                }
                is GmailAuthOutcome.NeedsConsent -> {
                    val req = IntentSenderRequest.Builder(res.pendingIntent.intentSender).build()
                    gmailAuthLauncher.launch(req)
                }
                is GmailAuthOutcome.Failed -> {
                    Toast.makeText(
                        this@MainActivity,
                        "Gmail OAuth: ${res.message}. Tip: Enable Notification Reader as an instant fallback!",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun showAddConnectorDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(this).apply { hint = "App / Workflow Name (e.g. Hermes, n8n, Slack)" }
        val etUrl = EditText(this).apply {
            hint = "Webhook URL (https://...)"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
        }
        val spMethod = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("POST", "GET"))
        }
        val etToken = EditText(this).apply {
            hint = "Bearer Token (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etDesc = EditText(this).apply { hint = "What does this connector do?" }

        box.addView(etName)
        box.addView(etUrl)
        box.addView(spMethod)
        box.addView(etToken)
        box.addView(etDesc)

        AlertDialog.Builder(this)
            .setTitle("Connect External App / Webhook")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val name = etName.text.toString().trim()
                val url = etUrl.text.toString().trim()
                if (name.isBlank() || url.isBlank()) {
                    Toast.makeText(this, "Name and URL are required", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                connectedAppsRepository.addOrUpdate(
                    name = name,
                    url = url,
                    method = spMethod.selectedItem.toString(),
                    bearerToken = etToken.text.toString(),
                    description = etDesc.text.toString()
                )
                refreshJarvisGreetingAndHud()
                Toast.makeText(this, "Connected '$name' to Yue Jarvis!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageConnectorsDialog() {
        val items = connectedAppsRepository.getAll()
        if (items.isEmpty()) {
            Toast.makeText(this, "No custom webhooks connected yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = items.map { "${it.name} (${it.method}) — ${it.url}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Connected External Apps (Tap to Remove)")
            .setItems(labels) { _, which ->
                val target = items[which]
                connectedAppsRepository.removeByName(target.name)
                Toast.makeText(this, "Disconnected ${target.name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ── GeminiLiveClient.Listener ──

    override fun onConnected() {
        runOnUiThread {
            isConnecting = false
            if (isMicActive) {
                if (!audioEngine.startRecording()) {
                    isMicActive = false
                    Toast.makeText(this, "Mic failed to start", Toast.LENGTH_SHORT).show()
                }
            }
            refreshStatusUi()
        }
    }

    override fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int) {
        audioEngine.enqueuePcm(pcmBytes, sampleRateHz)
    }

    override fun onInputTranscript(text: String) {
        runOnUiThread {
            currentUserTurn.append(text)
            renderTranscript()
        }
    }

    override fun onOutputTranscript(text: String) {
        runOnUiThread {
            if (currentUserTurn.isNotEmpty()) {
                val userUtterance = currentUserTurn.toString().trim()
                appendLine("You: $userUtterance")
                val saved = memoryRepository.ingestUserUtterance(userUtterance, "voice")
                if (saved.isNotEmpty()) {
                    appendLine("[Brain saved: ${saved.joinToString { it.content }}]")
                    refreshJarvisGreetingAndHud()
                }
                currentUserTurn.clear()
            }
            currentYueTurn.append(text)
            renderTranscript()
        }
    }

    override fun onToolCall(callId: String, name: String, args: JSONObject) {
        val resultMsg = when (name) {
            "save_memory" -> {
                val fact = args.optString("fact", "").trim()
                val cat = args.optString("category", "fact")
                if (fact.isNotBlank()) {
                    val saved = memoryRepository.addOrUpdate(cat, fact, "voice_tool")
                    runOnUiThread {
                        binding.jarvisOrbView.pulseNode("BRAIN")
                        prefs.lastAgentAction = "Brain saved (${saved.category})"
                        appendLine("[Brain saved (${saved.category}): ${saved.content}]")
                        refreshJarvisGreetingAndHud()
                        settingsRefreshHook?.invoke()
                    }
                    "Memory saved: ${saved.content}"
                } else {
                    "Ignored empty memory fact"
                }
            }

            "forget_memory" -> {
                val query = args.optString("query", "").trim()
                val removed = memoryRepository.forgetMatching(query)
                runOnUiThread {
                    binding.jarvisOrbView.pulseNode("BRAIN")
                    if (removed > 0) appendLine("[Brain removed $removed memory entry(s)]")
                    refreshJarvisGreetingAndHud()
                    settingsRefreshHook?.invoke()
                }
                "Removed $removed memory entries"
            }

            else -> {
                runOnUiThread {
                    binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.EXECUTING)
                }
                val actionResult = phoneAgentExecutor.executeTool(name, args)
                runOnUiThread {
                    binding.jarvisOrbView.pulseNode(actionResult.orbNodeKey)
                    prefs.lastAgentAction = actionResult.badgeText
                    appendLine("[Jarvis ⚡: ${actionResult.badgeText}]")
                    refreshJarvisGreetingAndHud()
                    refreshStatusUi()
                    settingsRefreshHook?.invoke()
                }
                actionResult.toolResponse
            }
        }
        liveClient.sendToolResponse(callId, name, resultMsg)
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        runOnUiThread {
            if (currentYueTurn.isNotEmpty()) {
                appendLine("Yue: ${currentYueTurn.toString().trim()} [interrupted]")
                currentYueTurn.clear()
            }
            renderTranscript()
            refreshStatusUi()
        }
    }

    override fun onTurnComplete() {
        audioEngine.markTurnComplete()
        runOnUiThread {
            val userText = currentUserTurn.toString().trim()
            val yueText = currentYueTurn.toString().trim()
            if (userText.isNotEmpty()) {
                appendLine("You: $userText")
                val saved = memoryRepository.ingestUserUtterance(userText, "voice")
                if (saved.isNotEmpty()) {
                    appendLine("[Brain saved: ${saved.joinToString { it.content }}]")
                    refreshJarvisGreetingAndHud()
                }
                currentUserTurn.clear()
            }
            if (yueText.isNotEmpty()) {
                appendLine("Yue: $yueText")
                currentYueTurn.clear()
            }
            if (userText.isNotEmpty() || yueText.isNotEmpty()) {
                memoryRepository.logConversationTurn(userText, yueText)
            }
            renderTranscript()
            refreshStatusUi()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            isConnecting = false
            isMicActive = false
            audioEngine.stopRecording()
            binding.jarvisOrbView.setOrbState(JarvisOrbView.OrbState.IDLE)
            setStatus("Error: $message", R.color.accent_red)
            appendLine("[Live Socket Error: $message]")
            binding.btnMic.setImageResource(R.drawable.ic_mic_off)
            Toast.makeText(this, "Gemini Live error: $message", Toast.LENGTH_LONG).show()
            settingsRefreshHook?.invoke()
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
            isConnecting = false
            isMicActive = false
            audioEngine.stopRecording()
            refreshStatusUi()
        }
    }

    override fun onPause() {
        super.onPause()
        isActivityPaused.set(true)
        binding.jarvisOrbView.setPaused(true)
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused.set(false)
        binding.jarvisOrbView.setPaused(false)
        refreshJarvisGreetingAndHud()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            if (transcriptBuffer.length > 1500) {
                transcriptBuffer.delete(0, transcriptBuffer.length - 1000)
            }
        }
    }

    override fun onDestroy() {
        settingsRefreshHook = null
        mainHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        audioEngine.release()
        liveClient.disconnect()
        super.onDestroy()
    }
}
