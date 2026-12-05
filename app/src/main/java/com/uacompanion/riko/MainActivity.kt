package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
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
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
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
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), VoiceSessionManager.Callback {

    private enum class PendingMicAction { NONE, HANDS_FREE, PUSH_TO_TALK, HEY_YUE_TOGGLE }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var memoryRepository: MemoryRepository
    private lateinit var connectedAppsRepository: ConnectedAppsRepository
    private lateinit var profileDataManager: ProfileDataManager
    private lateinit var phoneAgentExecutor: PhoneAgentExecutor
    private lateinit var voiceSessionManager: VoiceSessionManager
    private lateinit var vrmAvatarController: VrmAvatarController

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isActivityPaused = AtomicBoolean(false)
    private val levelDispatchPending = AtomicBoolean(false)

    @Volatile
    private var pendingVoiceLevel: Float = 0f

    @Volatile
    private var pendingVoiceSpeaking: Boolean = false

    private var pendingMicAction = PendingMicAction.NONE
    private var latestBackendStatusText = "Direct Gemini Mode"
    private var isSyncingDropdownSwitches = false

    private val transcriptBuffer = StringBuilder()
    private val currentUserTurn = StringBuilder()
    private val currentYueTurn = StringBuilder()

    private var settingsRefreshHook: (() -> Unit)? = null
    private var profileRefreshHook: (() -> Unit)? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingMicAction
            pendingMicAction = PendingMicAction.NONE
            settingsRefreshHook?.invoke()
            if (!granted) {
                Toast.makeText(this, "Microphone permission is required for voice chat", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            when (action) {
                PendingMicAction.HANDS_FREE -> voiceSessionManager.toggleHandsFreeMic()
                PendingMicAction.PUSH_TO_TALK -> voiceSessionManager.startPushToTalk()
                PendingMicAction.HEY_YUE_TOGGLE -> enableHeyYueAssistant()
                PendingMicAction.NONE -> Unit
            }
        }

    private val screenCaptureConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                ScreenCaptureManager.saveConsent(res.resultCode, res.data)
                YueAgentForegroundService.startForProjection(this)
                prefs.screenReadingEnabled = true
                Toast.makeText(this, "Screen reading enabled cleanly", Toast.LENGTH_SHORT).show()
            } else {
                prefs.screenReadingEnabled = false
                Toast.makeText(this, "Screen reading permission cancelled", Toast.LENGTH_SHORT).show()
            }
            syncDropdownSwitches()
            settingsRefreshHook?.invoke()
        }

    private val profilePhotoPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) saveSelectedProfilePhoto(uri)
        }

    private val vrmPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importCustomVrm(uri)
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
                        settingsRefreshHook?.invoke()
                        Toast.makeText(this, "Gmail Inbox connected!", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    Toast.makeText(this, "Gmail auth error: ${e.message}", Toast.LENGTH_LONG).show()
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
        profileDataManager = ProfileDataManager(prefs)
        phoneAgentExecutor = PhoneAgentExecutor(
            context = this,
            prefs = prefs,
            memoryRepository = memoryRepository,
            connectedAppsRepository = connectedAppsRepository,
            profileDataManager = profileDataManager,
            confirmSensitiveAction = { summary -> promptUserSensitiveAction(summary) }
        )

        voiceSessionManager = VoiceSessionManager(
            prefs = prefs,
            buildSystemPrompt = { memoryRepository.buildEnrichedSystemPrompt(prefs.systemPrompt) },
            executeToolAsync = { _, name, args -> executeToolAndLog(name, args) },
            callback = this
        )

        vrmAvatarController = VrmAvatarController(
            context = this,
            prefs = prefs,
            container = binding.vrmContainer,
            onStatusUpdate = { _ -> mainHandler.post { settingsRefreshHook?.invoke() } }
        )

        YueAccessibilityService.onAutomationStateChanged = { active, step ->
            mainHandler.post {
                binding.automationBanner.visibility = if (active) View.VISIBLE else View.GONE
                if (step.isNotBlank()) {
                    binding.tvAutomationStep.text = step
                }
            }
        }

        if (FirebaseBackend.currentUser(this, prefs) != null) {
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread {
                    profileRefreshHook?.invoke()
                    settingsRefreshHook?.invoke()
                }
            }
        }

        setupControls()
        applyThemePreset(prefs.themePreset)
        vrmAvatarController.syncEnabledState()
        syncDropdownSwitches()
        updateVoiceUiState(VoiceSessionState.IDLE, null)
        checkOptionalBackendHealth()

        if (prefs.apiKey.isBlank()) {
            mainHandler.postDelayed({ showProfileAndMemoryDialog() }, 350L)
        }
    }

    private fun executeToolAndLog(name: String, args: JSONObject): String {
        return when (name) {
            "save_memory" -> {
                val fact = args.optString("fact", "").trim()
                val cat = args.optString("category", "fact")
                if (fact.isNotBlank()) {
                    val saved = memoryRepository.addOrUpdate(cat, fact, "voice_tool")
                    runOnUiThread {
                        appendLine("[Memory saved (${saved.category}): ${saved.content}]")
                        profileRefreshHook?.invoke()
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
                    if (removed > 0) appendLine("[Removed $removed memory entries]")
                    profileRefreshHook?.invoke()
                    settingsRefreshHook?.invoke()
                }
                "Removed $removed memory entries"
            }
            else -> {
                val res = phoneAgentExecutor.executeTool(name, args)
                runOnUiThread {
                    prefs.lastAgentAction = res.badgeText
                    appendLine("[Yue Action • ${res.badgeText}]")
                    profileRefreshHook?.invoke()
                    settingsRefreshHook?.invoke()
                }
                res.toolResponse
            }
        }
    }

    private fun promptUserSensitiveAction(summary: String): Boolean {
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        runOnUiThread {
            if (isFinishing || isDestroyed) {
                latch.countDown()
                return@runOnUiThread
            }
            AlertDialog.Builder(this)
                .setTitle("Confirm Sensitive Action")
                .setMessage(summary)
                .setCancelable(false)
                .setPositiveButton("Allow") { _, _ ->
                    approved.set(true)
                    latch.countDown()
                }
                .setNegativeButton("Deny") { _, _ ->
                    approved.set(false)
                    latch.countDown()
                }
                .show()
        }
        try {
            latch.await(25L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            return false
        }
        return approved.get()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnProfile.setOnClickListener { showProfileAndMemoryDialog() }
        binding.yueTitlePill.setOnClickListener { toggleChatPanel() }
        binding.btnToggleChat.setOnClickListener { toggleChatPanel() }
        binding.btnCloseChat.setOnClickListener { toggleChatPanel(forceShow = false) }
        binding.btnChatConnectApps.setOnClickListener { showConnectAppsDialog() }

        binding.btnMenu.setOnClickListener { toggleDropdownMenu() }
        binding.settingsDropdownScrim.setOnClickListener { hideDropdownMenu() }

        binding.btnStopAutomation.setOnClickListener {
            YueAccessibilityService.stopAutomation()
            ScreenCaptureManager.clearConsent()
            binding.automationBanner.visibility = View.GONE
            Toast.makeText(this, "Screen automation stopped", Toast.LENGTH_SHORT).show()
        }

        binding.btnScreenVision.setOnClickListener { showQuickVisionAndMusicMenu() }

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
            if (prefs.pushToTalk) return@setOnClickListener
            if (prefs.apiKey.isBlank()) {
                showProfileAndMemoryDialog()
                return@setOnClickListener
            }
            if (!hasMicPermission()) {
                pendingMicAction = PendingMicAction.HANDS_FREE
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            voiceSessionManager.toggleHandsFreeMic()
        }

        binding.btnMic.setOnTouchListener { _, event ->
            if (!prefs.pushToTalk) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (prefs.apiKey.isBlank()) {
                        showProfileAndMemoryDialog()
                    } else if (!hasMicPermission()) {
                        pendingMicAction = PendingMicAction.PUSH_TO_TALK
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        voiceSessionManager.startPushToTalk()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    voiceSessionManager.stopPushToTalk()
                    true
                }
                else -> false
            }
        }

        // Top-right Rox Settings Dropdown controls
        binding.rowDropColour.setOnClickListener { showColourPickerDialog() }
        binding.btnOpenFullSettings.setOnClickListener {
            hideDropdownMenu()
            showFullSettingsDialog()
        }

        val dropSwitchListener = CompoundButton.OnCheckedChangeListener { buttonView, isChecked ->
            if (isSyncingDropdownSwitches) return@OnCheckedChangeListener
            when (buttonView.id) {
                R.id.swDropScreenReading -> handleScreenReadingToggle(isChecked)
                R.id.swDropScreenControl -> handleScreenControlToggle(isChecked)
                R.id.swDropHeyYue -> handleHeyYueToggle(isChecked)
                R.id.swDropBubbleHeyYue -> prefs.bubbleOnHeyYue = isChecked
                R.id.swDropCallAssistant -> prefs.callAssistantEnabled = isChecked
                R.id.swDropNotifAccess -> handleNotificationAccessToggle()
            }
        }
        binding.swDropScreenReading.setOnCheckedChangeListener(dropSwitchListener)
        binding.swDropScreenControl.setOnCheckedChangeListener(dropSwitchListener)
        binding.swDropHeyYue.setOnCheckedChangeListener(dropSwitchListener)
        binding.swDropBubbleHeyYue.setOnCheckedChangeListener(dropSwitchListener)
        binding.swDropCallAssistant.setOnCheckedChangeListener(dropSwitchListener)
        binding.swDropNotifAccess.setOnCheckedChangeListener(dropSwitchListener)
    }

    private fun toggleChatPanel(forceShow: Boolean? = null) {
        val nextShow = forceShow ?: (binding.chatDrawerPanel.visibility != View.VISIBLE)
        binding.chatDrawerPanel.visibility = if (nextShow) View.VISIBLE else View.GONE
        binding.bottomVoiceDock.visibility = if (nextShow) View.GONE else View.VISIBLE
        if (nextShow) renderTranscript()
    }

    private fun toggleDropdownMenu() {
        if (binding.settingsDropdownScrim.visibility == View.VISIBLE) {
            hideDropdownMenu()
        } else {
            syncDropdownSwitches()
            binding.settingsDropdownScrim.visibility = View.VISIBLE
        }
    }

    private fun hideDropdownMenu() {
        binding.settingsDropdownScrim.visibility = View.GONE
    }

    private fun syncDropdownSwitches() {
        isSyncingDropdownSwitches = true
        binding.swDropScreenReading.isChecked = prefs.screenReadingEnabled && ScreenCaptureManager.hasConsent
        binding.swDropScreenControl.isChecked = YueAccessibilityService.isEnabled(this)
        binding.swDropHeyYue.isChecked = prefs.heyYueEnabled && hasMicPermission()
        binding.swDropBubbleHeyYue.isChecked = prefs.bubbleOnHeyYue
        binding.swDropCallAssistant.isChecked = prefs.callAssistantEnabled
        binding.swDropNotifAccess.isChecked = YueNotificationListener.isEnabled(this)
        binding.viewDropColourDot.backgroundTintList = ColorStateList.valueOf(prefs.themePreset.accentColor)
        isSyncingDropdownSwitches = false
    }

    private fun applyThemePreset(preset: RoxThemePreset) {
        prefs.themePreset = preset
        binding.jarvisOrbView.setThemePreset(preset)
        binding.roxWaveformView.setThemePreset(preset)
        binding.viewDropColourDot.backgroundTintList = ColorStateList.valueOf(preset.accentColor)
        binding.micOuterHalo.backgroundTintList = ColorStateList.valueOf(
            Color.argb(46, Color.red(preset.accentColor), Color.green(preset.accentColor), Color.blue(preset.accentColor))
        )
    }

    private fun showColourPickerDialog() {
        val presets = RoxThemePreset.entries
        val names = presets.map { it.label }.toTypedArray()
        val idx = presets.indexOf(prefs.themePreset).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Choose Yue Theme Colour")
            .setSingleChoiceItems(names, idx) { d, which ->
                applyThemePreset(presets[which])
                d.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun handleScreenReadingToggle(enable: Boolean) {
        if (enable) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureConsentLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            prefs.screenReadingEnabled = false
            ScreenCaptureManager.clearConsent()
            if (!prefs.heyYueEnabled) {
                YueAgentForegroundService.stop(this)
            }
            syncDropdownSwitches()
            settingsRefreshHook?.invoke()
        }
    }

    private fun handleScreenControlToggle(enable: Boolean) {
        prefs.screenControlEnabled = enable
        val active = YueAccessibilityService.isEnabled(this)
        if (enable && !active) {
            Toast.makeText(
                this,
                "Enable 'Yue Screen Agent' in Android Accessibility Settings",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } else if (!enable && active) {
            Toast.makeText(
                this,
                "To turn off Screen Control, toggle 'Yue Screen Agent' off in Android Settings",
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        syncDropdownSwitches()
        settingsRefreshHook?.invoke()
    }

    private fun handleHeyYueToggle(enable: Boolean) {
        if (enable) {
            if (!hasMicPermission()) {
                pendingMicAction = PendingMicAction.HEY_YUE_TOGGLE
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            enableHeyYueAssistant()
        } else {
            prefs.heyYueEnabled = false
            if (!prefs.screenReadingEnabled) {
                YueAgentForegroundService.stop(this)
            }
            syncDropdownSwitches()
            settingsRefreshHook?.invoke()
        }
    }

    private fun enableHeyYueAssistant() {
        prefs.heyYueEnabled = true
        YueAgentForegroundService.startForAssistant(this)
        Toast.makeText(this, "Hey Yue assistant readiness active", Toast.LENGTH_SHORT).show()
        syncDropdownSwitches()
        settingsRefreshHook?.invoke()
    }

    private fun handleNotificationAccessToggle() {
        Toast.makeText(
            this,
            "Toggle 'Yue Notification & Media Reader' in Android Notification Access",
            Toast.LENGTH_LONG
        ).show()
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun showQuickVisionAndMusicMenu() {
        val options = arrayOf(
            "Analyze Screen Now (OCR & Visible UI)",
            "Check Music Playback Status",
            "Connect Apps, Gmail & Webhooks",
            "Run Self Test Diagnostics"
        )
        AlertDialog.Builder(this)
            .setTitle("Yue Device Actions")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        if (!prefs.screenReadingEnabled || !ScreenCaptureManager.hasConsent) {
                            handleScreenReadingToggle(true)
                        } else {
                            Thread {
                                val res = ScreenCaptureManager.captureAndAnalyze(
                                    this,
                                    prefs,
                                    "Summarize what is currently on my screen."
                                )
                                runOnUiThread {
                                    appendLine("[Screen Vision]: ${res.toolResponse.take(600)}")
                                    toggleChatPanel(forceShow = true)
                                }
                            }.start()
                        }
                    }
                    1 -> {
                        Thread {
                            val res = phoneAgentExecutor.executeTool(
                                "control_music",
                                JSONObject().put("command", "status")
                            )
                            runOnUiThread {
                                Toast.makeText(this, res.toolResponse, Toast.LENGTH_LONG).show()
                            }
                        }.start()
                    }
                    2 -> showConnectAppsDialog()
                    3 -> runSelfTestAndShowDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun sendTypedMessage() {
        val text = binding.inputMessage.text.toString().trim()
        if (text.isEmpty()) return
        if (prefs.apiKey.isBlank()) {
            showProfileAndMemoryDialog()
            return
        }
        binding.inputMessage.setText("")
        appendLine("You: $text")
        val saved = memoryRepository.ingestUserUtterance(text, "text")
        if (saved.isNotEmpty()) {
            appendLine("[Memory saved: ${saved.joinToString { it.content }}]")
        }
        voiceSessionManager.sendTextTurn(text)
    }

    // ── VoiceSessionManager.Callback ──

    override fun onStateChanged(state: VoiceSessionState, statusMessage: String?) {
        runOnUiThread {
            updateVoiceUiState(state, statusMessage)
            settingsRefreshHook?.invoke()
        }
    }

    override fun onVoiceLevel(level: Float, isSpeaking: Boolean) {
        pendingVoiceLevel = level
        pendingVoiceSpeaking = isSpeaking
        if (isActivityPaused.get()) return
        if (levelDispatchPending.compareAndSet(false, true)) {
            mainHandler.post {
                levelDispatchPending.set(false)
                if (!isActivityPaused.get()) {
                    binding.jarvisOrbView.setVoiceLevel(pendingVoiceLevel)
                    binding.roxWaveformView.setVoiceState(
                        pendingVoiceLevel,
                        voiceSessionManager.currentState == VoiceSessionState.LISTENING ||
                            voiceSessionManager.currentState == VoiceSessionState.SPEAKING
                    )
                    vrmAvatarController.setMouthLevel(pendingVoiceLevel, pendingVoiceSpeaking)
                }
            }
        }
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
                val u = currentUserTurn.toString().trim()
                appendLine("You: $u")
                val saved = memoryRepository.ingestUserUtterance(u, "voice")
                if (saved.isNotEmpty()) {
                    appendLine("[Memory saved: ${saved.joinToString { it.content }}]")
                    profileRefreshHook?.invoke()
                }
                currentUserTurn.clear()
            }
            currentYueTurn.append(text)
            renderTranscript()
        }
    }

    override fun onTurnComplete() {
        runOnUiThread {
            val u = currentUserTurn.toString().trim()
            val y = currentYueTurn.toString().trim()
            if (u.isNotEmpty()) {
                appendLine("You: $u")
                val saved = memoryRepository.ingestUserUtterance(u, "voice")
                if (saved.isNotEmpty()) {
                    appendLine("[Memory saved: ${saved.joinToString { it.content }}]")
                }
                currentUserTurn.clear()
            }
            if (y.isNotEmpty()) {
                appendLine("Yue: $y")
                currentYueTurn.clear()
            }
            if (u.isNotEmpty() || y.isNotEmpty()) {
                memoryRepository.logConversationTurn(u, y)
            }
            renderTranscript()
        }
    }

    override fun onInterrupted() {
        runOnUiThread {
            if (currentYueTurn.isNotEmpty()) {
                appendLine("Yue: ${currentYueTurn.toString().trim()} [interrupted]")
                currentYueTurn.clear()
            }
            renderTranscript()
        }
    }

    override fun onSessionError(message: String) {
        runOnUiThread {
            appendLine("[Voice Socket Error: $message]")
            Toast.makeText(this, "Yue Voice: $message", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateVoiceUiState(state: VoiceSessionState, customMsg: String?) {
        binding.jarvisOrbView.setSessionState(state)
        val preset = prefs.themePreset

        val statusLabel = when (state) {
            VoiceSessionState.IDLE -> getString(R.string.status_idle)
            VoiceSessionState.CONNECTING -> getString(R.string.status_connecting)
            VoiceSessionState.CONNECTED -> getString(R.string.status_connected)
            VoiceSessionState.LISTENING -> getString(R.string.status_ready)
            VoiceSessionState.PROCESSING -> customMsg ?: getString(R.string.status_processing)
            VoiceSessionState.SPEAKING -> getString(R.string.status_speaking)
            VoiceSessionState.RECONNECTING -> customMsg ?: getString(R.string.status_reconnecting)
            VoiceSessionState.ERROR -> customMsg ?: "Connection error — tap mic to retry"
        }
        binding.tvMicStatus.text = statusLabel

        val activeVoice = state == VoiceSessionState.LISTENING || state == VoiceSessionState.SPEAKING
        binding.roxWaveformView.setVoiceState(pendingVoiceLevel, activeVoice)
        binding.micOuterHalo.visibility = if (activeVoice) View.VISIBLE else View.INVISIBLE

        if (activeVoice || state == VoiceSessionState.CONNECTED || state == VoiceSessionState.PROCESSING) {
            binding.btnMic.setImageResource(R.drawable.ic_mic)
            binding.btnMic.backgroundTintList = ColorStateList.valueOf(
                Color.argb(95, Color.red(preset.accentColor), Color.green(preset.accentColor), Color.blue(preset.accentColor))
            )
            binding.btnMic.imageTintList = ColorStateList.valueOf(preset.orbCoreLight)
        } else {
            binding.btnMic.setImageResource(R.drawable.ic_mic_off)
            binding.btnMic.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#24FFFFFF"))
            binding.btnMic.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.text_primary)
            )
        }

        val dotColor = when (state) {
            VoiceSessionState.IDLE -> ContextCompat.getColor(this, R.color.text_muted)
            VoiceSessionState.CONNECTING, VoiceSessionState.RECONNECTING -> ContextCompat.getColor(this, R.color.accent_amber)
            VoiceSessionState.ERROR -> ContextCompat.getColor(this, R.color.accent_red)
            else -> preset.accentColor
        }
        binding.topStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
    }

    // ── Profile & Memory Modal (Rox Screenshot 4 & 5) ──

    private fun showProfileAndMemoryDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_profile_memory, null)
        val btnClose = view.findViewById<View>(R.id.btnCloseProfile)
        val ivPhoto = view.findViewById<ImageView>(R.id.ivProfilePhoto)
        val etFirst = view.findViewById<EditText>(R.id.etFirstName)
        val etLast = view.findViewById<EditText>(R.id.etLastName)
        val tvVoiceLbl = view.findViewById<TextView>(R.id.tvVoiceSelectionLabel)
        val btnMale = view.findViewById<TextView>(R.id.btnVoiceMalePuck)
        val btnFemale = view.findViewById<TextView>(R.id.btnVoiceFemaleKore)
        val etKey = view.findViewById<EditText>(R.id.etProfileApiKey)
        val btnShowKey = view.findViewById<TextView>(R.id.btnToggleApiKeyVis)
        val btnClearKey = view.findViewById<TextView>(R.id.btnClearApiKey)
        val etAlways = view.findViewById<EditText>(R.id.etAlwaysRemembered)

        val headerSaved = view.findViewById<View>(R.id.headerSavedByYue)
        val tvSavedTitle = view.findViewById<TextView>(R.id.tvSavedByYueTitle)
        val tvSavedBody = view.findViewById<TextView>(R.id.tvSavedByYueBody)
        val btnEditSaved = view.findViewById<View>(R.id.btnEditSavedMemories)

        val headerRem = view.findViewById<View>(R.id.headerReminders)
        val tvRemTitle = view.findViewById<TextView>(R.id.tvRemindersTitle)
        val btnAddRem = view.findViewById<View>(R.id.btnAddReminderInline)
        val boxRem = view.findViewById<LinearLayout>(R.id.boxRemindersList)

        val headerRout = view.findViewById<View>(R.id.headerRoutines)
        val tvRoutTitle = view.findViewById<TextView>(R.id.tvRoutinesTitle)
        val btnAddRout = view.findViewById<View>(R.id.btnAddRoutineInline)
        val boxRout = view.findViewById<LinearLayout>(R.id.boxRoutinesList)

        val tvSyncHint = view.findViewById<TextView>(R.id.tvProfileSyncHint)
        val btnSave = view.findViewById<Button>(R.id.btnSaveProfile)
        val tvAcctEmail = view.findViewById<TextView>(R.id.tvProfileAccountEmail)
        val tvProvider = view.findViewById<TextView>(R.id.tvAccountProviderTag)
        val btnSignIn = view.findViewById<Button>(R.id.btnProfileGoogleSignIn)
        val btnSignOut = view.findViewById<Button>(R.id.btnProfileSignOut)
        val btnDelAcct = view.findViewById<View>(R.id.btnProfileDeleteAccount)
        val btnSelfTest = view.findViewById<Button>(R.id.btnProfileSelfTest)

        etFirst.setText(prefs.firstName)
        etLast.setText(prefs.lastName)
        etKey.setText(prefs.apiKey)
        etAlways.setText(prefs.alwaysRememberedMemory)

        var selectedVoice = prefs.voice
        var keyVisible = false

        fun updateVoiceButtons() {
            val isMale = selectedVoice.equals("Puck", ignoreCase = true) ||
                selectedVoice.equals("Charon", ignoreCase = true) ||
                selectedVoice.equals("Fenrir", ignoreCase = true)
            tvVoiceLbl.text = if (isMale) "Voice: Male ($selectedVoice)" else "Voice: Female ($selectedVoice)"
            btnMale.setBackgroundResource(if (isMale) R.drawable.bg_rox_glass_pill else 0)
            btnFemale.setBackgroundResource(if (!isMale) R.drawable.bg_rox_glass_pill else 0)
        }

        btnMale.setOnClickListener {
            selectedVoice = "Puck"
            updateVoiceButtons()
        }
        btnFemale.setOnClickListener {
            selectedVoice = "Kore"
            updateVoiceButtons()
        }
        updateVoiceButtons()

        btnShowKey.setOnClickListener {
            keyVisible = !keyVisible
            etKey.inputType = if (keyVisible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            etKey.setSelection(etKey.text?.length ?: 0)
            btnShowKey.text = if (keyVisible) "Hide" else "Show"
        }
        btnClearKey.setOnClickListener {
            etKey.setText("")
            prefs.apiKey = ""
        }

        fun refreshProfileLists() {
            val photoFile = File(prefs.profilePhotoPath)
            if (prefs.profilePhotoPath.isNotBlank() && photoFile.exists()) {
                val bmp = BitmapFactory.decodeFile(photoFile.absolutePath)
                if (bmp != null) {
                    ivPhoto.setPadding(0, 0, 0, 0)
                    ivPhoto.imageTintList = null
                    ivPhoto.setImageBitmap(bmp)
                }
            }

            val savedList = memoryRepository.getAll()
            tvSavedTitle.text = "Saved by Yue (${savedList.size})"
            tvSavedBody.text = if (savedList.isEmpty()) {
                "Nothing saved yet. Say 'Yue, remember this...'"
            } else {
                savedList.joinToString("\n\n") { "• [${it.category}] ${it.content}" }
            }

            val reminders = profileDataManager.getReminders()
            tvRemTitle.text = "Reminders (${reminders.size})"
            boxRem.removeAllViews()
            if (reminders.isEmpty()) {
                boxRem.addView(TextView(this).apply {
                    text = "No reminders yet. Say 'Remind me to…' or tap + Add."
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                })
            } else {
                for (r in reminders) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, 6, 0, 6)
                    }
                    val tv = TextView(this).apply {
                        text = "${if (r.completed) "✓ " else "• "}${r.text}"
                        textSize = 13f
                        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val rm = TextView(this).apply {
                        text = "✕"
                        textSize = 14f
                        setPadding(16, 0, 4, 0)
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                        setOnClickListener {
                            profileDataManager.removeReminderById(r.id)
                            refreshProfileLists()
                        }
                    }
                    row.addView(tv)
                    row.addView(rm)
                    boxRem.addView(row)
                }
            }

            val routines = profileDataManager.getRoutines()
            tvRoutTitle.text = "Routines (${routines.size})"
            boxRout.removeAllViews()
            for (rt in routines) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_rox_glass_pill)
                    setPadding(24, 16, 20, 16)
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.bottomMargin = 10
                    layoutParams = lp
                }
                val topRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                val tvT = TextView(this).apply {
                    text = rt.title
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val btnRun = TextView(this).apply {
                    text = "Run"
                    textSize = 12f
                    setPadding(14, 2, 14, 2)
                    setTextColor(ContextCompat.getColor(context, R.color.accent_mint))
                    setOnClickListener {
                        voiceSessionManager.sendTextTurn("Run my '${rt.title}' routine (${rt.steps}).")
                        Toast.makeText(this@MainActivity, "Running '${rt.title}'…", Toast.LENGTH_SHORT).show()
                    }
                }
                val btnDel = TextView(this).apply {
                    text = "✕"
                    textSize = 14f
                    setPadding(12, 0, 0, 0)
                    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                    setOnClickListener {
                        profileDataManager.removeRoutineById(rt.id)
                        refreshProfileLists()
                    }
                }
                val tvS = TextView(this).apply {
                    text = rt.steps
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                }
                topRow.addView(tvT)
                topRow.addView(btnRun)
                topRow.addView(btnDel)
                card.addView(topRow)
                card.addView(tvS)
                boxRout.addView(card)
            }

            val user = FirebaseBackend.currentUser(this, prefs)
            if (user != null) {
                tvAcctEmail.text = user.email ?: user.displayName ?: user.uid
                tvProvider.text = "Google / Cloud"
                tvSyncHint.text = "Cloud Sync: ${prefs.lastCloudSyncStatus}"
                btnSignIn.visibility = View.GONE
                btnSignOut.visibility = View.VISIBLE
            } else {
                tvAcctEmail.text = "Local device storage active"
                tvProvider.text = "No server account needed"
                tvSyncHint.text = "No server account needed"
                btnSignIn.visibility = View.VISIBLE
                btnSignOut.visibility = View.GONE
            }
        }

        headerSaved.setOnClickListener {
            tvSavedBody.visibility = if (tvSavedBody.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        headerRem.setOnClickListener {
            boxRem.visibility = if (boxRem.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        headerRout.setOnClickListener {
            boxRout.visibility = if (boxRout.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        btnEditSaved.setOnClickListener { showAddManualMemoryDialog() }
        btnAddRem.setOnClickListener {
            boxRem.visibility = View.VISIBLE
            showAddReminderDialog { refreshProfileLists() }
        }
        btnAddRout.setOnClickListener {
            boxRout.visibility = View.VISIBLE
            showAddRoutineDialog { refreshProfileLists() }
        }
        ivPhoto.setOnClickListener { profilePhotoPicker.launch("image/*") }

        btnSignIn.setOnClickListener { launchAccountSignInOptions() }
        btnSignOut.setOnClickListener {
            FirebaseBackend.signOut(this, prefs)
            refreshProfileLists()
            Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
        }
        btnDelAcct.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Delete Account Data")
                .setMessage("Sign out & delete Firebase Auth user if signed in, or clear local profile data?")
                .setPositiveButton("Delete") { _, _ ->
                    uiScope.launch {
                        val user = FirebaseBackend.currentUser(this@MainActivity, prefs)
                        if (user != null) {
                            FirebaseBackend.deleteCurrentAccount(this@MainActivity, prefs)
                        }
                        prefs.firstName = ""
                        prefs.lastName = ""
                        prefs.alwaysRememberedMemory = ""
                        memoryRepository.clearAll()
                        refreshProfileLists()
                        Toast.makeText(this@MainActivity, "Account & local profile cleared", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        btnSelfTest.setOnClickListener { runSelfTestAndShowDialog() }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .create()

        btnClose.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            prefs.firstName = etFirst.text.toString()
            prefs.lastName = etLast.text.toString()
            prefs.voice = selectedVoice
            prefs.apiKey = etKey.text.toString()
            prefs.alwaysRememberedMemory = etAlways.text.toString()
            if (prefs.firstName.isNotBlank()) {
                val full = listOf(prefs.firstName, prefs.lastName).filter { it.isNotBlank() }.joinToString(" ")
                memoryRepository.addOrUpdate("identity", "User's name is $full", "profile")
            }
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread { profileRefreshHook?.invoke() }
            }
            Toast.makeText(this, "Profile & Memory saved!", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        profileRefreshHook = { refreshProfileLists() }
        dialog.setOnDismissListener { profileRefreshHook = null }
        refreshProfileLists()
        dialog.show()
    }

    private fun saveSelectedProfilePhoto(uri: Uri) {
        try {
            val dest = File(filesDir, "profile_avatar.jpg")
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            }
            prefs.profilePhotoPath = dest.absolutePath
            profileRefreshHook?.invoke()
            Toast.makeText(this, "Profile photo updated", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Photo error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAddReminderDialog(onAdded: () -> Unit) {
        val et = EditText(this).apply { hint = "e.g. Call clinic at 5 PM" }
        AlertDialog.Builder(this)
            .setTitle("New Reminder")
            .setView(et)
            .setPositiveButton("Add") { _, _ ->
                if (profileDataManager.addReminder(et.text.toString()) != null) {
                    onAdded()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddRoutineDialog(onAdded: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etTitle = EditText(this).apply { hint = "Routine name (e.g. Evening Wrap)" }
        val etSteps = EditText(this).apply { hint = "Steps (e.g. check_emails -> music_relax)" }
        box.addView(etTitle)
        box.addView(etSteps)
        AlertDialog.Builder(this)
            .setTitle("New Routine")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                if (profileDataManager.addRoutine(etTitle.text.toString(), etSteps.text.toString()) != null) {
                    onAdded()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchAccountSignInOptions() {
        if (!FirebaseBackend.isConfigured(this, prefs)) {
            AlertDialog.Builder(this)
                .setTitle("Link Firebase First")
                .setMessage("Import your google-services.json file to enable Google Sign-In & Firebase cloud sync.")
                .setPositiveButton("Pick google-services.json") { _, _ ->
                    googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*"))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val opts = arrayOf("Continue with Google Sign-In", "Sign In / Create Account with Email")
        AlertDialog.Builder(this)
            .setTitle("Yue Account")
            .setItems(opts) { _, which ->
                if (which == 0) launchGoogleSignInFlow() else showEmailAuthDialog()
            }
            .show()
    }

    // ── Complete 12-Section Settings & Diagnostics Sheet ──

    private fun showFullSettingsDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)

        val btnEmerald = view.findViewById<Button>(R.id.btnThemeEmerald)
        val btnCyan = view.findViewById<Button>(R.id.btnThemeCyan)
        val btnViolet = view.findViewById<Button>(R.id.btnThemeViolet)
        val btnRose = view.findViewById<Button>(R.id.btnThemeRose)

        val swScreenRead = view.findViewById<SwitchMaterial>(R.id.swSetScreenReading)
        val swScreenCtrl = view.findViewById<SwitchMaterial>(R.id.swSetScreenControl)
        val swHeyYue = view.findViewById<SwitchMaterial>(R.id.swSetHeyYue)
        val swBgAssist = view.findViewById<SwitchMaterial>(R.id.swSetBackgroundAssistant)
        val swNotif = view.findViewById<SwitchMaterial>(R.id.swSetNotificationAccess)
        val swSensitive = view.findViewById<SwitchMaterial>(R.id.swSetSensitiveConfirm)
        val tvPermSummary = view.findViewById<TextView>(R.id.tvPermissionsSummary)
        val btnGrantMic = view.findViewById<Button>(R.id.btnGrantMicPermission)
        val btnOpenAcc = view.findViewById<Button>(R.id.btnOpenAccessibilitySettings)

        val etApiKey = view.findViewById<EditText>(R.id.etApiKey)
        val spModel = view.findViewById<Spinner>(R.id.spModel)
        val spVoice = view.findViewById<Spinner>(R.id.spVoice)
        val etPrompt = view.findViewById<EditText>(R.id.etSystemPrompt)
        val swPtt = view.findViewById<SwitchMaterial>(R.id.swPushToTalk)
        val swV1Voice = view.findViewById<SwitchMaterial>(R.id.swV1MinimalVoice)
        val btnResetPrompt = view.findViewById<Button>(R.id.btnResetPrompt)

        val swEnableVrm = view.findViewById<SwitchMaterial>(R.id.swEnableVrmAvatar)
        val tvVrmStatus = view.findViewById<TextView>(R.id.tvVrmStatus)
        val spVrmQuality = view.findViewById<Spinner>(R.id.spVrmQuality)
        val btnImportVrm = view.findViewById<Button>(R.id.btnImportVrm)
        val btnResetVrm = view.findViewById<Button>(R.id.btnResetDefaultVrm)

        val tvFb = view.findViewById<TextView>(R.id.tvFirebaseStatus)
        val tvFolder = view.findViewById<TextView>(R.id.tvMemoryFolderStatus)
        val etBackendUrl = view.findViewById<EditText>(R.id.etBackendUrl)
        val btnPickGs = view.findViewById<Button>(R.id.btnImportGoogleServices)
        val btnPickFolder = view.findViewById<Button>(R.id.btnSelectMemoryFolder)
        val btnConnectApps = view.findViewById<Button>(R.id.btnOpenConnectApps)
        val btnTestBackend = view.findViewById<Button>(R.id.btnTestBackendHealth)
        val tvSha1 = view.findViewById<TextView>(R.id.tvSigningSha1)
        val tvDiag = view.findViewById<TextView>(R.id.tvDiagnostics)
        val btnSelfTest = view.findViewById<Button>(R.id.btnRefreshDiagnostics)
        val btnClearLogs = view.findViewById<Button>(R.id.btnClearCrashes)

        etApiKey.setText(prefs.apiKey)
        etPrompt.setText(prefs.systemPrompt)
        etBackendUrl.setText(prefs.backendServerUrl)
        swPtt.isChecked = prefs.pushToTalk
        swV1Voice.isChecked = prefs.v1MinimalVoiceMode
        swSensitive.isChecked = prefs.requireSensitiveConfirmation

        spModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Prefs.SUPPORTED_MODELS)
        spModel.setSelection(Prefs.SUPPORTED_MODELS.indexOf(prefs.model).coerceAtLeast(0))

        spVoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Prefs.SUPPORTED_VOICES)
        spVoice.setSelection(Prefs.SUPPORTED_VOICES.indexOf(prefs.voice).coerceAtLeast(0))

        val qualityNames = VrmQuality.entries.map { it.title }
        spVrmQuality.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, qualityNames)
        spVrmQuality.setSelection(VrmQuality.entries.indexOf(prefs.vrmQuality).coerceAtLeast(0))

        var populating = false
        fun refreshDialogState() {
            populating = true
            swScreenRead.isChecked = prefs.screenReadingEnabled && ScreenCaptureManager.hasConsent
            swScreenCtrl.isChecked = YueAccessibilityService.isEnabled(this)
            swHeyYue.isChecked = prefs.heyYueEnabled && hasMicPermission()
            swBgAssist.isChecked = prefs.bubbleOnHeyYue && prefs.callAssistantEnabled
            swNotif.isChecked = YueNotificationListener.isEnabled(this)
            swEnableVrm.isChecked = prefs.vrmEnabled

            val micState = if (hasMicPermission()) "Granted" else "Denied"
            val accState = if (YueAccessibilityService.isEnabled(this)) "Active" else "Inactive"
            val projState = if (ScreenCaptureManager.hasConsent) "Consented" else "Off"
            val notifState = if (YueNotificationListener.isEnabled(this)) "Active" else "Off"
            tvPermSummary.text = "7. Mic: $micState | 8. Accessibility: $accState | ScreenCap: $projState | Notif: $notifState"

            tvVrmStatus.text = vrmAvatarController.lastTelemetrySummary
            val fbReady = FirebaseBackend.isConfigured(this, prefs)
            val fbParsed = if (fbReady) FirebaseBackend.parseGoogleServicesJson(prefs.firebaseConfigJson, packageName) else null
            tvFb.text = "Firebase: ${if (fbReady) "Linked (${fbParsed?.projectId ?: "OK"})" else "Not linked"}"
            tvFolder.text = if (memoryRepository.isLocalFolderConfigured()) {
                "SAF Folder: ${prefs.localMemoryFolderLabel}"
            } else {
                "SAF Folder: Not selected"
            }
            tvSha1.text = "App Signing SHA-1: ${FirebaseBackend.getAppSigningSha1(this)}"
            tvDiag.text = buildDiagnosticsReport()
            populating = false
        }

        btnEmerald.setOnClickListener { applyThemePreset(RoxThemePreset.EMERALD) }
        btnCyan.setOnClickListener { applyThemePreset(RoxThemePreset.CYAN) }
        btnViolet.setOnClickListener { applyThemePreset(RoxThemePreset.VIOLET) }
        btnRose.setOnClickListener { applyThemePreset(RoxThemePreset.ROSE) }

        swScreenRead.setOnCheckedChangeListener { _, checked ->
            if (!populating) handleScreenReadingToggle(checked)
        }
        swScreenCtrl.setOnCheckedChangeListener { _, checked ->
            if (!populating) handleScreenControlToggle(checked)
        }
        swHeyYue.setOnCheckedChangeListener { _, checked ->
            if (!populating) handleHeyYueToggle(checked)
        }
        swBgAssist.setOnCheckedChangeListener { _, checked ->
            if (!populating) {
                prefs.bubbleOnHeyYue = checked
                prefs.callAssistantEnabled = checked
                syncDropdownSwitches()
            }
        }
        swNotif.setOnCheckedChangeListener { _, _ ->
            if (!populating) handleNotificationAccessToggle()
        }
        swSensitive.setOnCheckedChangeListener { _, checked ->
            if (!populating) prefs.requireSensitiveConfirmation = checked
        }
        swEnableVrm.setOnCheckedChangeListener { _, checked ->
            if (!populating) {
                prefs.vrmEnabled = checked
                vrmAvatarController.syncEnabledState()
                refreshDialogState()
            }
        }

        btnGrantMic.setOnClickListener {
            if (hasMicPermission()) {
                Toast.makeText(this, "Microphone permission is already granted", Toast.LENGTH_SHORT).show()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
        btnOpenAcc.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        btnResetPrompt.setOnClickListener {
            prefs.resetSystemPromptToDefault()
            etPrompt.setText(prefs.systemPrompt)
        }
        btnImportVrm.setOnClickListener { vrmPickerLauncher.launch(arrayOf("*/*")) }
        btnResetVrm.setOnClickListener {
            vrmAvatarController.switchToDefaultModel()
            refreshDialogState()
            Toast.makeText(this, "Switched to Default Yue VRM", Toast.LENGTH_SHORT).show()
        }
        btnPickGs.setOnClickListener { googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*")) }
        btnPickFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        btnConnectApps.setOnClickListener { showConnectAppsDialog() }
        btnTestBackend.setOnClickListener {
            prefs.backendServerUrl = etBackendUrl.text.toString()
            uiScope.launch {
                val res = ExternalBackendClient.checkHealth(prefs)
                latestBackendStatusText = res.label
                refreshDialogState()
                Toast.makeText(this@MainActivity, res.label, Toast.LENGTH_LONG).show()
            }
        }
        btnSelfTest.setOnClickListener {
            tvDiag.text = buildDiagnosticsReport()
            Toast.makeText(this, "Diagnostics refreshed", Toast.LENGTH_SHORT).show()
        }
        btnClearLogs.setOnClickListener {
            prefs.clearCrashReports()
            prefs.clearActionLogs()
            refreshDialogState()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Yue Settings & Diagnostics")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                prefs.apiKey = etApiKey.text.toString()
                prefs.model = spModel.selectedItem.toString()
                prefs.voice = spVoice.selectedItem.toString()
                prefs.systemPrompt = etPrompt.text.toString().ifBlank { Prefs.DEFAULT_SYSTEM_PROMPT }
                prefs.pushToTalk = swPtt.isChecked
                prefs.v1MinimalVoiceMode = swV1Voice.isChecked
                prefs.backendServerUrl = etBackendUrl.text.toString()
                val qSel = VrmQuality.entries[spVrmQuality.selectedItemPosition]
                vrmAvatarController.applyQuality(qSel)
                checkOptionalBackendHealth()
                Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .create()

        settingsRefreshHook = { refreshDialogState() }
        dialog.setOnDismissListener { settingsRefreshHook = null }
        refreshDialogState()
        dialog.show()
    }

    private fun buildDiagnosticsReport(): String {
        val diag = voiceSessionManager.getAudioDiagnostics()
        val (wsSent, wsRecv) = voiceSessionManager.getWsCounters()
        val cap = DeviceCapability.inspect(
            this,
            vrmAvatarController.maxWebGlTextureSize,
            vrmAvatarController.gpuRendererName
        )
        return buildString {
            appendLine("=== YUE 2.0 SYSTEM DIAGNOSTICS ===")
            appendLine("Voice State : ${voiceSessionManager.currentState}")
            appendLine("Live Socket : ${voiceSessionManager.getLastWsStatus()} (Tx=$wsSent Rx=$wsRecv)")
            appendLine("API Key     : ${Prefs.maskSecret(prefs.apiKey)}")
            appendLine("Orb FPS     : ${binding.jarvisOrbView.currentFps} FPS | Theme: ${prefs.themePreset.label}")
            appendLine("VRM Status  : ${vrmAvatarController.lastTelemetrySummary}")
            appendLine("Device RAM  : ${cap.availableRamMb}/${cap.totalRamMb} MB free (${cap.tier.label}, ${cap.thermalLabel})")
            appendLine("Audio I/O   : In=${diag.inputSampleRateHz}Hz(${diag.activeMicSource}, ${diag.micChunksSent}pkts) Out=${diag.outputSampleRateHz}Hz Q=${diag.queueDepth} Drop=${diag.queueOverflows}")
            appendLine("Music State : ${phoneAgentExecutor.musicStatusSummary()}")
            appendLine("Permissions : Mic=${hasMicPermission()} | Acc=${YueAccessibilityService.isEnabled(this@MainActivity)} | Notif=${YueNotificationListener.isEnabled(this@MainActivity)} | ScreenCap=${ScreenCaptureManager.hasConsent}")
            appendLine("Backend     : $latestBackendStatusText")
            appendLine("Gmail OAuth : ${if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not linked"} | Apps=${connectedAppsRepository.getAll().size}")
            appendLine("--- Recent Action Logs ---")
            appendLine(prefs.actionLogsText.ifBlank { "No actions logged yet" })
            appendLine("--- Crash Reports ---")
            append(prefs.getCrashReports())
        }
    }

    private fun runSelfTestAndShowDialog() {
        val report = buildDiagnosticsReport()
        val tv = TextView(this).apply {
            text = report
            setPadding(44, 24, 44, 24)
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Yue Self Test Diagnostics")
            .setView(scroll)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun importCustomVrm(uri: Uri) {
        try {
            val docName = DocumentFile.fromSingleUri(this, uri)?.name ?: "custom_avatar.vrm"
            contentResolver.openInputStream(uri)?.use { stream ->
                val res = vrmAvatarController.importAndValidateVrm(stream, docName)
                if (res.isSuccess) {
                    Toast.makeText(this, res.getOrDefault("VRM imported"), Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        "Invalid VRM: ${res.exceptionOrNull()?.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "VRM import error: ${e.message}", Toast.LENGTH_LONG).show()
        }
        settingsRefreshHook?.invoke()
    }

    private fun checkOptionalBackendHealth() {
        uiScope.launch {
            latestBackendStatusText = ExternalBackendClient.checkHealth(prefs).label
            settingsRefreshHook?.invoke()
        }
    }

    // ── Firebase Auth, Memory Brain, Connect Apps Helpers ──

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
                    settingsRefreshHook?.invoke()
                    profileRefreshHook?.invoke()
                    Toast.makeText(this, "Folder linked: $label ($status)", Toast.LENGTH_LONG).show()
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Folder error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importGoogleServicesConfig(uri: Uri) {
        try {
            val rawJson = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                ?: throw IllegalStateException("Unable to read selected JSON")
            val parsed = FirebaseBackend.parseGoogleServicesJson(rawJson, packageName)
                ?: throw IllegalStateException("Invalid google-services.json format")
            prefs.firebaseConfigJson = rawJson
            if (parsed.webClientId.isNotBlank()) prefs.firebaseWebClientId = parsed.webClientId
            val ok = FirebaseBackend.ensureInitialized(this, prefs)
            settingsRefreshHook?.invoke()
            profileRefreshHook?.invoke()
            Toast.makeText(
                this,
                if (ok) "Linked Firebase: ${parsed.projectId}" else "Firebase init failed",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Firebase error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun launchGoogleSignInFlow() {
        uiScope.launch {
            val res = FirebaseBackend.signInWithGoogle(this@MainActivity, prefs)
            if (res.isSuccess) {
                val user = res.getOrNull()
                if (!user?.displayName.isNullOrBlank()) {
                    memoryRepository.addOrUpdate("identity", "User's name is ${user?.displayName}", "google_auth")
                }
                memoryRepository.syncWithCloudAndFolder {
                    runOnUiThread {
                        profileRefreshHook?.invoke()
                        settingsRefreshHook?.invoke()
                    }
                }
                Toast.makeText(this@MainActivity, "Signed in as ${user?.email}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, "Sign-In: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showEmailAuthDialog() {
        val box = LinearLayout(this).apply {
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
        box.addView(etName)
        box.addView(etEmail)
        box.addView(etPass)

        AlertDialog.Builder(this)
            .setTitle("Yue Account (Firebase Auth)")
            .setView(box)
            .setPositiveButton("Sign In") { _, _ ->
                uiScope.launch {
                    val r = FirebaseBackend.signInWithEmail(this@MainActivity, prefs, etEmail.text.toString(), etPass.text.toString())
                    if (r.isSuccess) {
                        memoryRepository.syncWithCloudAndFolder {
                            runOnUiThread { profileRefreshHook?.invoke() }
                        }
                        Toast.makeText(this@MainActivity, "Signed in!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Login failed: ${r.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNeutralButton("Create Account") { _, _ ->
                uiScope.launch {
                    val r = FirebaseBackend.signUpWithEmail(
                        this@MainActivity,
                        prefs,
                        etEmail.text.toString(),
                        etPass.text.toString(),
                        etName.text.toString()
                    )
                    if (r.isSuccess) {
                        memoryRepository.syncWithCloudAndFolder {
                            runOnUiThread { profileRefreshHook?.invoke() }
                        }
                        Toast.makeText(this@MainActivity, "Account created!", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Sign up failed: ${r.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAddManualMemoryDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val spCat = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("identity", "work", "preference", "fact"))
        }
        val etFact = EditText(this).apply { hint = "Remember something important about you" }
        box.addView(spCat)
        box.addView(etFact)

        AlertDialog.Builder(this)
            .setTitle("Save Memory")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val txt = etFact.text.toString().trim()
                if (txt.isNotEmpty()) {
                    memoryRepository.addOrUpdate(spCat.selectedItem.toString(), txt, "manual")
                    profileRefreshHook?.invoke()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showConnectAppsDialog() {
        val gmailLinked = prefs.gmailAccessToken.isNotBlank()
        val connectors = connectedAppsRepository.getAll()
        val options = arrayOf(
            if (gmailLinked) "Refresh Gmail Inbox OAuth" else "Connect Gmail Inbox (OAuth)",
            "+ Add External Webhook / n8n / Hermes App",
            "Manage Connected Webhooks (${connectors.size})"
        )
        AlertDialog.Builder(this)
            .setTitle("Connect External Apps & Gmail")
            .setItems(options) { _, idx ->
                when (idx) {
                    0 -> authorizeGmailInbox()
                    1 -> showAddConnectorDialog()
                    2 -> showManageConnectorsDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun authorizeGmailInbox() {
        uiScope.launch {
            when (val res = GmailApiClient.authorizeOrRefresh(this@MainActivity, prefs)) {
                is GmailAuthOutcome.Authorized -> Toast.makeText(this@MainActivity, "Gmail Inbox authorized!", Toast.LENGTH_LONG).show()
                is GmailAuthOutcome.NeedsConsent -> gmailAuthLauncher.launch(IntentSenderRequest.Builder(res.pendingIntent.intentSender).build())
                is GmailAuthOutcome.Failed -> Toast.makeText(this@MainActivity, "Gmail OAuth: ${res.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showAddConnectorDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etName = EditText(this).apply { hint = "App / Workflow Name" }
        val etUrl = EditText(this).apply { hint = "Webhook URL (https://...)" }
        val spMethod = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("POST", "GET"))
        }
        val etToken = EditText(this).apply { hint = "Bearer Token (optional)" }
        val etDesc = EditText(this).apply { hint = "Description" }
        box.addView(etName)
        box.addView(etUrl)
        box.addView(spMethod)
        box.addView(etToken)
        box.addView(etDesc)
        AlertDialog.Builder(this)
            .setTitle("Add Connected App")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                connectedAppsRepository.addOrUpdate(
                    name = etName.text.toString(),
                    url = etUrl.text.toString(),
                    method = spMethod.selectedItem.toString(),
                    bearerToken = etToken.text.toString(),
                    description = etDesc.text.toString()
                )
                Toast.makeText(this, "Webhook added", Toast.LENGTH_SHORT).show()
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
            .setTitle("Connected Apps (Tap to Remove)")
            .setItems(labels) { _, which ->
                connectedAppsRepository.removeByName(items[which].name)
                Toast.makeText(this, "Removed ${items[which].name}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun appendLine(line: String) {
        if (transcriptBuffer.length > 5000) {
            transcriptBuffer.delete(0, transcriptBuffer.length - 3000)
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
            "Tap the Mic button to talk to Yue, or type below."
        }
        binding.transcriptScroll.post {
            binding.transcriptScroll.fullScroll(View.FOCUS_DOWN)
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

    override fun onPause() {
        super.onPause()
        isActivityPaused.set(true)
        binding.jarvisOrbView.setPaused(true)
        binding.roxWaveformView.setPaused(true)
        vrmAvatarController.setPaused(true)
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused.set(false)
        binding.jarvisOrbView.setPaused(false)
        binding.roxWaveformView.setPaused(false)
        vrmAvatarController.setPaused(false)
        vrmAvatarController.pushSystemPressure()
        syncDropdownSwitches()
        settingsRefreshHook?.invoke()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            if (transcriptBuffer.length > 1500) {
                transcriptBuffer.delete(0, transcriptBuffer.length - 1000)
            }
            vrmAvatarController.pushSystemPressure()
        }
    }

    override fun onDestroy() {
        YueAccessibilityService.onAutomationStateChanged = null
        settingsRefreshHook = null
        profileRefreshHook = null
        mainHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        voiceSessionManager.release()
        vrmAvatarController.dispose()
        super.onDestroy()
    }
}
