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
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import com.google.android.gms.auth.api.identity.Identity
import com.uacompanion.riko.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), VoiceSessionManager.Callback {

    enum class ScreenId {
        HOME, CHAT, PROFILE, SETTINGS, LIVE_MODEL, STUDIO, GALLERY, MONITOR, ABOUT
    }

    private enum class PendingMicAction { NONE, START_LIVE_SESSION, HEY_YUE_TOGGLE }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var memoryRepository: MemoryRepository
    private lateinit var connectedAppsRepository: ConnectedAppsRepository
    private lateinit var profileDataManager: ProfileDataManager
    private lateinit var phoneAgentExecutor: PhoneAgentExecutor
    private lateinit var voiceSessionManager: VoiceSessionManager
    private lateinit var vrmAvatarController: VrmAvatarController
    private lateinit var yueOrbController: YueOrbWebController
    private var useNativeOrbFallback = true

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isActivityPaused = AtomicBoolean(false)
    private val levelDispatchPending = AtomicBoolean(false)

    @Volatile
    private var pendingLipSync: LipSyncFrame = LipSyncFrame.SILENT

    @Volatile
    private var pendingMicLevel: Float = 0f

    private var activeScreen: ScreenId = ScreenId.HOME
    private var pendingMicAction = PendingMicAction.NONE
    private var latestBackendStatusText = "Direct Gemini Mode"
    private var lastFailedPrompt = ""
    private var currentCameraMode = "upper"
    private var currentEmotion = YueEmotion.CALM
    private var currentAnimLabel = "Idle Breathing"
    private var isSyncingSettingsSwitches = false
    private var isSyncingProfileControls = false
    private var isKeyVisibleInProfile = false
    private val textRequestInFlight = AtomicBoolean(false)

    private val chatMessages = mutableListOf<ChatMessage>()
    private val currentUserTurn = StringBuilder()
    private val currentYueTurn = StringBuilder()

    private val monitorRefreshRunnable = object : Runnable {
        override fun run() {
            if (activeScreen == ScreenId.MONITOR && !isActivityPaused.get()) {
                refreshMonitorScreen()
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingMicAction
            pendingMicAction = PendingMicAction.NONE
            refreshSettingsScreen()
            if (!granted) {
                showToast("Microphone permission is required for live voice")
                return@registerForActivityResult
            }
            when (action) {
                PendingMicAction.START_LIVE_SESSION -> startLiveSessionWithForegroundContinuity()
                PendingMicAction.HEY_YUE_TOGGLE -> enableHeyYueAssistant()
                PendingMicAction.NONE -> Unit
            }
        }

    private val screenCaptureConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                prefs.screenReadingEnabled = true
                ScreenCaptureManager.activateSessionAsync(this, res.resultCode, res.data) { ok, err ->
                    runOnUiThread {
                        if (ok) {
                            showToast("Screen reading active")
                        } else {
                            showToast(err ?: "Screen capture setup failed")
                        }
                        refreshSettingsScreen()
                    }
                }
            } else {
                prefs.screenReadingEnabled = false
                ScreenCaptureManager.stopProjectionSession()
                YueAgentForegroundService.stopProjectionOnly(this)
                showToast("Screen reading permission cancelled")
                refreshSettingsScreen()
            }
        }

    private val profilePhotoPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) saveSelectedProfilePhoto(uri)
        }

    private val vrmPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importCustomVrm(uri)
        }

    private val galleryImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importGalleryMedia(uri)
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
                        refreshSettingsScreen()
                        showToast("Gmail Inbox connected!")
                    }
                } catch (e: Exception) {
                    showToast("Gmail auth error: ${e.message}")
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        YueRuntime.ensureInitialized(applicationContext)
        prefs = YueRuntime.prefs
        installCrashRecorder()
        memoryRepository = YueRuntime.memoryRepository
        connectedAppsRepository = YueRuntime.connectedAppsRepository
        profileDataManager = YueRuntime.profileDataManager
        phoneAgentExecutor = YueRuntime.phoneAgentExecutor
        voiceSessionManager = YueRuntime.voiceSessionManager

        YueRuntime.uiConfirmationHandler = { summary -> promptUserSensitiveAction(summary) }
        YueRuntime.addUiListener(this)
        YueRuntime.onWakeStateChanged = { _, _ ->
            mainHandler.post { refreshSettingsScreen() }
        }
        YueRuntime.onToolExecuted = { canonical, summary ->
            mainHandler.post {
                appendChatMessage(ChatMessage.Sender.SYSTEM, summary)
                if (canonical == "save_memory" || canonical == "forget_memory") {
                    if (activeScreen == ScreenId.PROFILE) refreshProfileScreen()
                } else if (activeScreen == ScreenId.MONITOR) {
                    refreshMonitorScreen()
                }
            }
        }
        YueRuntime.commandEngine.onCommandUpdated = { rec ->
            mainHandler.post {
                if (rec.status == CommandStatus.RUNNING || rec.status == CommandStatus.VERIFYING) {
                    binding.automationBanner.visibility = View.VISIBLE
                    binding.tvAutomationStep.text = "${rec.actionName}: ${rec.currentStep}"
                } else if (rec.status == CommandStatus.SUCCESS || rec.status == CommandStatus.FAILED) {
                    if (YueAccessibilityService.currentAutomationStep.isBlank()) {
                        binding.automationBanner.visibility = View.GONE
                    }
                    if (activeScreen == ScreenId.MONITOR) refreshMonitorScreen()
                }
            }
        }

        yueOrbController = YueOrbWebController(
            context = this,
            prefs = prefs,
            container = binding.incHome.orbWebSlot,
            onFallbackChanged = { fallback ->
                useNativeOrbFallback = fallback
                updateHomeAvatarViewMode()
            }
        )

        vrmAvatarController = VrmAvatarController(
            context = this,
            prefs = prefs,
            initialContainer = binding.incHome.vrmHomeSlot,
            onStatusUpdate = { _ ->
                mainHandler.post {
                    refreshVrmUiMetadata()
                    if (activeScreen == ScreenId.MONITOR) refreshMonitorScreen()
                }
            },
            onCrashStateChanged = { crashed, msg ->
                mainHandler.post { updateVrmCrashUi(crashed, msg) }
            }
        )

        YueAccessibilityService.onAutomationStateChanged = { active, step ->
            mainHandler.post {
                binding.automationBanner.visibility = if (active) View.VISIBLE else View.GONE
                if (step.isNotBlank()) {
                    binding.tvAutomationStep.text = step
                }
            }
        }
        YueAccessibilityService.onConnectionChanged = {
            mainHandler.post { refreshSettingsScreen() }
        }
        ScreenCaptureManager.onSessionStateChanged = {
            mainHandler.post { refreshSettingsScreen() }
        }

        // Restore eligible background readiness after app process restart
        if (prefs.heyYueEnabled && hasMicPermission()) {
            YueAgentForegroundService.startForAssistant(this)
        }
        if (intent?.getBooleanExtra(YueRuntime.EXTRA_WAKE_TRIGGERED, false) == true) {
            mainHandler.postDelayed({ showToast(YueRuntime.buildWakeGreetingText()) }, 250L)
        }

        if (FirebaseBackend.currentUser(this, prefs) != null) {
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread {
                    refreshProfileScreen()
                    refreshSettingsScreen()
                }
            }
        }

        seedInitialChatMessage()
        setupDrawerNavigation()
        setupHomeScreen()
        setupChatScreen()
        setupProfileScreen()
        setupSettingsScreen()
        setupLiveModelScreen()
        setupStudioScreen()
        setupMonitorScreen()
        setupGalleryScreen()
        setupAboutScreen()
        setupBackNavigation()

        applyThemePreset(prefs.themePreset)
        applyOrbProfile(prefs.orbProfile)
        binding.incHome.jarvisOrbView.setReducedMotion(prefs.reducedMotion)
        yueOrbController.ensureInitialized()
        yueOrbController.setReducedMotion(prefs.reducedMotion)
        updateHomeAvatarViewMode()
        refreshAllScreens()
        updateVoiceUiState(VoiceSessionState.IDLE, null)
        checkOptionalBackendHealth()
        if (prefs.apiKey.isNotBlank()) {
            Thread { GeminiModelCatalog.discoverModels(prefs.apiKey) }.start()
        }
    }

    private fun seedInitialChatMessage() {
        val persisted = memoryRepository.getRecentConversationPairs(20)
        if (persisted.isNotEmpty()) {
            for ((idx, pair) in persisted.withIndex()) {
                if (pair.first.isNotBlank()) {
                    chatMessages.add(
                        ChatMessage("hist-u-$idx", ChatMessage.Sender.USER, pair.first, "Earlier")
                    )
                }
                if (pair.second.isNotBlank()) {
                    chatMessages.add(
                        ChatMessage("hist-y-$idx", ChatMessage.Sender.YUE, pair.second, "Earlier", toolBadge = "Remembered")
                    )
                }
            }
            chatMessages.lastOrNull { it.sender == ChatMessage.Sender.YUE }?.let {
                binding.incHome.homeSpeechText.text = it.text
            }
            return
        }
        chatMessages.add(
            ChatMessage(
                id = "m-welcome",
                sender = ChatMessage.Sender.YUE,
                text = "Welcome to Yue 2.2 (v5.3.0). Say 'Hey Yue' anytime, tap Start Live Session for voice, or send a message below.",
                time = nowTime(),
                toolBadge = "Yue 2.2 · Gemini Ready"
            )
        )
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerOverlay.visibility == View.VISIBLE -> closeDrawer()
                    binding.incHome.homeChatSheet.visibility == View.VISIBLE ->
                        binding.incHome.homeChatSheet.visibility = View.GONE
                    activeScreen != ScreenId.HOME -> navigateTo(ScreenId.HOME)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // ── Navigation Drawer & Screen Routing ──

    private fun setupDrawerNavigation() {
        binding.btnCloseDrawer.setOnClickListener { closeDrawer() }
        binding.drawerBackdrop.setOnClickListener { closeDrawer() }

        binding.navOrb.setOnClickListener { navigateTo(ScreenId.HOME) }
        binding.navChat.setOnClickListener { navigateTo(ScreenId.CHAT) }
        binding.navProfile.setOnClickListener { navigateTo(ScreenId.PROFILE) }
        binding.navLive.setOnClickListener { navigateTo(ScreenId.LIVE_MODEL) }
        binding.navStudio.setOnClickListener { navigateTo(ScreenId.STUDIO) }
        binding.navGallery.setOnClickListener { navigateTo(ScreenId.GALLERY) }
        binding.navMonitor.setOnClickListener { navigateTo(ScreenId.MONITOR) }
        binding.navSettings.setOnClickListener { navigateTo(ScreenId.SETTINGS) }
        binding.navAbout.setOnClickListener { navigateTo(ScreenId.ABOUT) }

        binding.btnStopAutomation.setOnClickListener {
            YueAccessibilityService.stopAutomation()
            ScreenCaptureManager.stopProjectionSession()
            YueAgentForegroundService.stopProjectionOnly(this)
            binding.automationBanner.visibility = View.GONE
            refreshSettingsScreen()
            showToast("Screen automation stopped")
        }
    }

    private fun openDrawer() {
        binding.drawerOverlay.visibility = View.VISIBLE
    }

    private fun closeDrawer() {
        binding.drawerOverlay.visibility = View.GONE
    }

    private fun navigateTo(target: ScreenId) {
        activeScreen = target
        closeDrawer()
        binding.incHome.homeChatSheet.visibility = View.GONE

        binding.incHome.root.visibility = if (target == ScreenId.HOME) View.VISIBLE else View.GONE
        binding.incChat.root.visibility = if (target == ScreenId.CHAT) View.VISIBLE else View.GONE
        binding.incProfile.root.visibility = if (target == ScreenId.PROFILE) View.VISIBLE else View.GONE
        binding.incSettings.root.visibility = if (target == ScreenId.SETTINGS) View.VISIBLE else View.GONE
        binding.incLiveModel.root.visibility = if (target == ScreenId.LIVE_MODEL) View.VISIBLE else View.GONE
        binding.incStudio.root.visibility = if (target == ScreenId.STUDIO) View.VISIBLE else View.GONE
        binding.incGallery.root.visibility = if (target == ScreenId.GALLERY) View.VISIBLE else View.GONE
        binding.incMonitor.root.visibility = if (target == ScreenId.MONITOR) View.VISIBLE else View.GONE
        binding.incAbout.root.visibility = if (target == ScreenId.ABOUT) View.VISIBLE else View.GONE

        updateDrawerHighlight(target)

        val orbVisible = target == ScreenId.HOME && !prefs.homeVrmMode && !isActivityPaused.get()
        binding.incHome.jarvisOrbView.setPaused(!orbVisible || !useNativeOrbFallback)
        yueOrbController.setVisibleAndPaused(target == ScreenId.HOME && !prefs.homeVrmMode, isActivityPaused.get())

        // Attach single isolated VRM WebView to active VRM container (never duplicate WebViews!)
        when {
            target == ScreenId.LIVE_MODEL -> {
                vrmAvatarController.attachToContainer(binding.incLiveModel.vrmLiveSlot, true)
                vrmAvatarController.setPaused(isActivityPaused.get())
            }
            target == ScreenId.STUDIO -> {
                vrmAvatarController.attachToContainer(binding.incStudio.vrmStudioSlot, true)
                vrmAvatarController.setPaused(isActivityPaused.get())
            }
            target == ScreenId.HOME && prefs.homeVrmMode -> {
                vrmAvatarController.attachToContainer(binding.incHome.vrmHomeSlot, true)
                vrmAvatarController.setPaused(isActivityPaused.get())
            }
            else -> {
                vrmAvatarController.attachToContainer(binding.incHome.vrmHomeSlot, false)
            }
        }

        mainHandler.removeCallbacks(monitorRefreshRunnable)
        when (target) {
            ScreenId.CHAT -> renderChatLists()
            ScreenId.PROFILE -> refreshProfileScreen()
            ScreenId.SETTINGS -> refreshSettingsScreen()
            ScreenId.STUDIO -> refreshStudioScreen()
            ScreenId.GALLERY -> renderGalleryScreen()
            ScreenId.MONITOR -> {
                refreshMonitorScreen()
                mainHandler.postDelayed(monitorRefreshRunnable, 1000L)
            }
            else -> Unit
        }
    }

    private fun updateDrawerHighlight(target: ScreenId) {
        val map = mapOf(
            ScreenId.HOME to binding.navOrb,
            ScreenId.CHAT to binding.navChat,
            ScreenId.PROFILE to binding.navProfile,
            ScreenId.LIVE_MODEL to binding.navLive,
            ScreenId.STUDIO to binding.navStudio,
            ScreenId.GALLERY to binding.navGallery,
            ScreenId.MONITOR to binding.navMonitor,
            ScreenId.SETTINGS to binding.navSettings,
            ScreenId.ABOUT to binding.navAbout
        )
        for ((screen, row) in map) {
            val active = screen == target
            if (active) row.setBackgroundResource(R.drawable.bg_yue_drawer_item_active)
            else row.background = null
            val tv = row.getChildAt(1) as? TextView
            tv?.setTextColor(
                if (active) prefs.themePreset.textPrimaryColor else prefs.themePreset.textSecondaryColor
            )
        }
    }

    // ── Home Screen ──

    private fun setupHomeScreen() {
        val h = binding.incHome
        h.btnOpenDrawer.setOnClickListener { openDrawer() }
        h.btnHomeProfile.setOnClickListener { navigateTo(ScreenId.PROFILE) }
        h.btnHomeSettings.setOnClickListener { navigateTo(ScreenId.SETTINGS) }
        h.btnHomeOpenLiveVrm.setOnClickListener { navigateTo(ScreenId.LIVE_MODEL) }

        h.btnHomeToggleAvatar.setOnClickListener {
            if (!prefs.vrmEnabled) {
                prefs.vrmEnabled = true
            }
            prefs.homeVrmMode = !prefs.homeVrmMode
            updateHomeAvatarViewMode()
            if (activeScreen == ScreenId.HOME) {
                navigateTo(ScreenId.HOME)
            }
        }

        h.btnExpandHomeChat.setOnClickListener {
            val open = h.homeChatSheet.visibility != View.VISIBLE
            if (open) renderChatLists()
            h.homeChatSheet.visibility = if (open) View.VISIBLE else View.GONE
        }
        h.btnCloseHomeSheet.setOnClickListener { h.homeChatSheet.visibility = View.GONE }
        h.btnSheetOpenFullChat.setOnClickListener { navigateTo(ScreenId.CHAT) }

        // Prominent Live Session Start / End Toggle (Part 1 & Part 8)
        h.btnLiveSessionToggle.setOnClickListener { handleLiveSessionToggleClick() }

        // Tap-only Mic Button (NEVER Push-To-Talk!)
        h.btnHomeMic.setOnClickListener { handleMicButtonTap() }

        h.btnHomeSpeaker.setOnClickListener {
            val nextMuted = !voiceSessionManager.isSpeakerMuted()
            voiceSessionManager.setSpeakerMuted(nextMuted)
            updateSpeakerIcon(nextMuted)
            showToast(if (nextMuted) "Voice output muted" else "Voice output on")
        }

        h.btnHomeRestartAvatar.setOnClickListener {
            vrmAvatarController.restartAvatar()
            showToast("Restarting 3D Avatar...")
        }

        h.btnHomeQuickActions.setOnClickListener { showQuickVisionAndMusicMenu() }
        h.btnHomeSend.setOnClickListener { sendMessageFromInput(h.homeChatInput) }
        h.homeChatInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessageFromInput(h.homeChatInput)
                true
            } else {
                false
            }
        }
    }

    private fun updateHomeAvatarViewMode() {
        val h = binding.incHome
        val vrmOnHome = prefs.homeVrmMode && prefs.vrmEnabled
        h.btnHomeToggleAvatar.text = if (vrmOnHome) "3D VRM" else "Orb"
        h.jarvisOrbView.visibility = if (!vrmOnHome && useNativeOrbFallback) View.VISIBLE else View.GONE
        h.orbWebSlot.visibility = if (!vrmOnHome && !useNativeOrbFallback) View.VISIBLE else View.GONE
        h.jarvisOrbView.setPaused(vrmOnHome || !useNativeOrbFallback || activeScreen != ScreenId.HOME || isActivityPaused.get())
        yueOrbController.setVisibleAndPaused(!vrmOnHome && activeScreen == ScreenId.HOME, isActivityPaused.get())
        h.vrmHomeSlot.visibility = if (vrmOnHome) View.VISIBLE else View.GONE
        h.orbTouchHint.text = if (vrmOnHome) {
            "Drag to orbit 3D Yue · tap Orb above to switch"
        } else {
            "Touch & drag orb · reacts to voice"
        }
    }

    private fun handleLiveSessionToggleClick() {
        if (voiceSessionManager.isLiveSessionOn()) {
            voiceSessionManager.endLiveSession()
            if (!prefs.screenReadingEnabled && !prefs.heyYueEnabled) {
                YueAgentForegroundService.stop(this)
            }
            return
        }
        if (prefs.apiKey.isBlank()) {
            showToast("Enter your Gemini API Key first")
            navigateTo(ScreenId.PROFILE)
            return
        }
        if (!hasMicPermission()) {
            pendingMicAction = PendingMicAction.START_LIVE_SESSION
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startLiveSessionWithForegroundContinuity()
    }

    private fun startLiveSessionWithForegroundContinuity() {
        YueRuntime.wakeWordEngine.pauseForLiveSession()
        if (voiceSessionManager.startLiveSession()) {
            ensureNotificationPermissionIfNeeded()
            if (prefs.heyYueEnabled || prefs.bubbleOnHeyYue) {
                try {
                    YueAgentForegroundService.startForAssistant(this)
                } catch (_: Exception) {
                }
            }
        } else if (prefs.heyYueEnabled) {
            YueRuntime.wakeWordEngine.resumeAfterLiveSession()
        }
    }

    private fun handleMicButtonTap() {
        if (prefs.apiKey.isBlank()) {
            showToast("Enter your Gemini API Key first")
            navigateTo(ScreenId.PROFILE)
            return
        }
        if (!hasMicPermission()) {
            pendingMicAction = PendingMicAction.START_LIVE_SESSION
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        if (!voiceSessionManager.isLiveSessionOn()) {
            startLiveSessionWithForegroundContinuity()
        } else {
            val micActive = voiceSessionManager.toggleMicMute()
            showToast(if (micActive) "Microphone active" else "Microphone muted")
            updateVoiceUiState(voiceSessionManager.currentState, null)
        }
    }

    private fun updateSpeakerIcon(muted: Boolean) {
        binding.incHome.btnHomeSpeaker.setImageResource(
            if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_on
        )
    }

    // ── Chat Screen ──

    private fun setupChatScreen() {
        val c = binding.incChat
        c.btnChatBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        c.btnChatMenu.setOnClickListener { openDrawer() }
        c.btnChatLiveToggle.setOnClickListener { handleLiveSessionToggleClick() }
        c.btnChatClear.setOnClickListener {
            chatMessages.clear()
            currentUserTurn.clear()
            currentYueTurn.clear()
            memoryRepository.clearConversationHistory()
            seedInitialChatMessage()
            renderChatLists()
            showToast("Conversation cleared")
        }
        c.btnChatConnectApps.setOnClickListener { showConnectAppsDialog() }
        c.btnChatRetry.setOnClickListener {
            if (lastFailedPrompt.isNotBlank()) {
                c.chatToolBanner.visibility = View.GONE
                dispatchTextMessage(lastFailedPrompt)
            } else {
                handleLiveSessionToggleClick()
            }
        }
        c.btnChatSend.setOnClickListener { sendMessageFromInput(c.chatInput) }
        c.chatInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessageFromInput(c.chatInput)
                true
            } else {
                false
            }
        }
        c.btnChatNavOrb.setOnClickListener { navigateTo(ScreenId.HOME) }
        c.btnChatNavLive.setOnClickListener { navigateTo(ScreenId.LIVE_MODEL) }
        c.btnChatNavProfile.setOnClickListener { navigateTo(ScreenId.PROFILE) }
    }

    private fun sendMessageFromInput(inputField: EditText) {
        val text = inputField.text.toString().trim()
        if (text.isEmpty()) return
        if (prefs.apiKey.isBlank()) {
            showToast("Enter your Gemini API Key in Profile & Memory")
            navigateTo(ScreenId.PROFILE)
            return
        }
        inputField.setText("")
        lastFailedPrompt = text
        appendChatMessage(ChatMessage.Sender.USER, text)

        val saved = memoryRepository.ingestUserUtterance(text, "text")
        if (saved.isNotEmpty()) {
            appendChatMessage(
                ChatMessage.Sender.SYSTEM,
                "Saved memory: ${saved.joinToString { it.content }}"
            )
        }
        dispatchTextMessage(text)
    }

    private fun dispatchTextMessage(text: String) {
        if (voiceSessionManager.isLiveSessionOn() && voiceSessionManager.isWebSocketReady()) {
            binding.incChat.chatToolBanner.visibility = View.VISIBLE
            binding.incChat.chatToolBannerText.text = "Sending via Gemini Live…"
            binding.incChat.btnChatRetry.visibility = View.GONE
            voiceSessionManager.sendTextTurn(text)
            return
        }

        if (!textRequestInFlight.compareAndSet(false, true)) {
            showToast("Yue is still finishing the previous request…")
            return
        }

        // Use centralized GeminiModelCatalog REST model (gemini-3.5-flash-lite + 404 failover)
        // with full ToolRegistry execution and relevance-filtered memory context.
        binding.incChat.chatToolBanner.visibility = View.VISIBLE
        binding.incChat.chatToolBannerText.text = "Yue thinking & running tools…"
        binding.incChat.btnChatRetry.visibility = View.GONE

        Thread {
            try {
                val sysPrompt = memoryRepository.buildEnrichedSystemPrompt(
                    basePrompt = prefs.systemPrompt,
                    commandHistoryStore = YueRuntime.commandHistoryStore,
                    currentUserQuery = text
                )
                val recentTurns = memoryRepository.getRecentConversationPairs(
                    limit = 6,
                    activeSessionOnly = true
                )
                val res = GeminiTextFallbackClient.sendTextWithTools(
                    apiKey = prefs.apiKey,
                    systemPrompt = sysPrompt,
                    recentTurns = recentTurns,
                    userMessage = text,
                    preferredModel = prefs.textModel,
                    executeTool = { toolName, args -> executeToolAndLog(toolName, args) }
                )
                runOnUiThread {
                    binding.incChat.chatToolBanner.visibility = View.GONE
                    if (res.isSuccess) {
                        val cleanReply = YueResponseSanitizer.sanitizeOutputText(
                            res.getOrDefault("Done."),
                            YueRuntime.resolveUserFirstName()
                        )
                        appendChatMessage(ChatMessage.Sender.YUE, cleanReply, toolBadge = "Yue Command Engine")
                        memoryRepository.logConversationTurn(text, cleanReply)
                    } else {
                        val err = res.exceptionOrNull()?.message ?: "Request failed"
                        if (PipelineMetricsTracker.shouldEmitError(err)) {
                            appendChatMessage(ChatMessage.Sender.SYSTEM, "Chat error: $err", isError = true)
                        }
                        binding.incChat.chatToolBanner.visibility = View.VISIBLE
                        binding.incChat.chatToolBannerText.text = err
                        binding.incChat.btnChatRetry.visibility = View.VISIBLE
                    }
                }
            } finally {
                textRequestInFlight.set(false)
            }
        }.start()
    }

    private fun appendChatMessage(
        sender: ChatMessage.Sender,
        text: String,
        toolBadge: String? = null,
        isError: Boolean = false
    ) {
        if (text.isBlank()) return
        chatMessages.add(
            ChatMessage(
                id = "msg-${System.currentTimeMillis()}-${chatMessages.size}",
                sender = sender,
                text = text.trim(),
                time = nowTime(),
                toolBadge = toolBadge,
                isError = isError
            )
        )
        if (chatMessages.size > 120) {
            chatMessages.removeAt(0)
        }
        if (sender == ChatMessage.Sender.YUE || isError) {
            binding.incHome.homeSpeechText.text = text.trim()
        }
        renderChatLists()
    }

    private fun renderChatLists() {
        val preset = prefs.themePreset
        renderBubbleList(binding.incChat.chatMessagesList, chatMessages, preset, includeStreaming = true)
        renderBubbleList(binding.incHome.homeSheetMessages, chatMessages.takeLast(10), preset, includeStreaming = true)

        binding.incChat.chatScroll.post {
            binding.incChat.chatScroll.fullScroll(View.FOCUS_DOWN)
        }
        binding.incHome.homeSheetScroll.post {
            binding.incHome.homeSheetScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun renderBubbleList(
        container: LinearLayout,
        items: List<ChatMessage>,
        preset: YueThemePreset,
        includeStreaming: Boolean
    ) {
        container.removeAllViews()
        val displayItems = items.toMutableList()
        if (includeStreaming) {
            if (currentUserTurn.isNotEmpty()) {
                displayItems.add(
                    ChatMessage("stream-u", ChatMessage.Sender.USER, currentUserTurn.toString(), "Speaking…")
                )
            }
            if (currentYueTurn.isNotEmpty()) {
                displayItems.add(
                    ChatMessage("stream-y", ChatMessage.Sender.YUE, currentYueTurn.toString(), "Speaking…")
                )
            }
        }

        for (msg in displayItems) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 18
                layoutParams = lp
                gravity = when (msg.sender) {
                    ChatMessage.Sender.USER -> Gravity.END
                    ChatMessage.Sender.SYSTEM -> Gravity.CENTER_HORIZONTAL
                    ChatMessage.Sender.YUE -> Gravity.START
                }
            }

            if (msg.sender == ChatMessage.Sender.SYSTEM) {
                val sysPill = TextView(this).apply {
                    text = msg.text
                    textSize = 11f
                    setTextColor(if (msg.isError) Color.parseColor("#FDA4AF") else preset.orbCoreLight)
                    setBackgroundResource(R.drawable.bg_yue_glass_pill)
                    setPadding(24, 10, 24, 10)
                }
                row.addView(sysPill)
            } else {
                if (!msg.toolBadge.isNullOrBlank()) {
                    val badge = TextView(this).apply {
                        text = msg.toolBadge
                        textSize = 10f
                        setTextColor(preset.orbCoreLight)
                        setBackgroundResource(R.drawable.bg_yue_glass_pill)
                        setPadding(18, 6, 18, 6)
                        val blp = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        blp.bottomMargin = 6
                        layoutParams = blp
                    }
                    row.addView(badge)
                }

                val bubble = TextView(this).apply {
                    text = msg.text
                    textSize = 13.5f
                    setLineSpacing(4f, 1f)
                    setPadding(28, 20, 28, 20)
                    setTextIsSelectable(true)
                    maxWidth = (resources.displayMetrics.widthPixels * 0.78f).toInt()
                    if (msg.sender == ChatMessage.Sender.USER) {
                        setBackgroundResource(R.drawable.bg_yue_bubble_user)
                        setTextColor(Color.WHITE)
                    } else {
                        setBackgroundResource(R.drawable.bg_yue_surface_card)
                        setTextColor(if (msg.isError) Color.parseColor("#FDA4AF") else preset.textPrimaryColor)
                    }
                }
                val timeTv = TextView(this).apply {
                    text = msg.time
                    textSize = 10f
                    setTextColor(preset.textMutedColor)
                    setPadding(6, 4, 6, 0)
                }
                row.addView(bubble)
                row.addView(timeTv)
            }
            container.addView(row)
        }
    }

    // ── Profile & Memory Screen ──

    private fun setupProfileScreen() {
        val p = binding.incProfile
        p.btnProfileBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        p.ivProfilePhoto.setOnClickListener { profilePhotoPicker.launch("image/*") }

        p.accPersonalHeader.setOnClickListener { toggleVisibility(p.accPersonalBody) }
        p.accVoiceHeader.setOnClickListener { toggleVisibility(p.accVoiceBody) }
        p.accGeminiHeader.setOnClickListener { toggleVisibility(p.accGeminiBody) }
        p.accMemoryHeader.setOnClickListener { toggleVisibility(p.accMemoryBody) }
        p.accRoutinesHeader.setOnClickListener { toggleVisibility(p.accRoutinesBody) }
        p.accAccountHeader.setOnClickListener { toggleVisibility(p.accAccountBody) }

        p.spProfileVoice.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Prefs.SUPPORTED_VOICES)
        p.spProfileModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, Prefs.SUPPORTED_MODELS)
        p.spProfileAgentMode.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            JarvisAgentMode.entries.map { it.title }
        )

        p.btnToggleApiKeyVis.setOnClickListener {
            isKeyVisibleInProfile = !isKeyVisibleInProfile
            p.etProfileApiKey.inputType = if (isKeyVisibleInProfile) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            p.etProfileApiKey.setSelection(p.etProfileApiKey.text?.length ?: 0)
            p.btnToggleApiKeyVis.text = if (isKeyVisibleInProfile) "Hide" else "Show"
        }

        p.btnResetPrompt.setOnClickListener {
            prefs.resetSystemPromptToDefault()
            prefs.resetVoiceToV1Default()
            p.spProfileVoice.setSelection(Prefs.SUPPORTED_VOICES.indexOf(Prefs.DEFAULT_VOICE).coerceAtLeast(0))
            p.etProfileSystemPrompt.setText(prefs.systemPrompt)
            showToast("Restored V1 Anime Voice (Aoede) + Yue Prompt")
        }

        p.btnSaveProfileAll.setOnClickListener {
            prefs.firstName = p.etFirstName.text.toString()
            prefs.lastName = p.etLastName.text.toString()
            prefs.voice = p.spProfileVoice.selectedItem.toString()
            prefs.agentMode = JarvisAgentMode.entries[p.spProfileAgentMode.selectedItemPosition]
            prefs.apiKey = p.etProfileApiKey.text.toString()
            prefs.model = p.spProfileModel.selectedItem.toString()
            prefs.systemPrompt = p.etProfileSystemPrompt.text.toString().ifBlank { Prefs.DEFAULT_SYSTEM_PROMPT }
            prefs.alwaysRememberedMemory = p.etAlwaysRemembered.text.toString()

            if (prefs.firstName.isNotBlank()) {
                val full = listOf(prefs.firstName, prefs.lastName).filter { it.isNotBlank() }.joinToString(" ")
                memoryRepository.addOrUpdate("identity", "User's name is $full", "profile")
            }
            if (prefs.apiKey.isNotBlank()) {
                Thread {
                    val discovered = GeminiModelCatalog.discoverModels(prefs.apiKey, forceRefresh = true)
                    val validatedLive = GeminiModelCatalog.resolveValidatedLiveModel(prefs.apiKey, prefs.model)
                    if (validatedLive != prefs.model) prefs.model = validatedLive
                    runOnUiThread {
                        if (!isDestroyed) refreshProfileScreen()
                        if (discovered.isNotEmpty()) {
                            showToast("Verified ${discovered.size} Gemini models")
                        }
                    }
                }.start()
            }
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread { refreshProfileScreen() }
            }
            refreshProfileScreen()
            refreshSettingsScreen()
            showToast("Profile & Gemini config saved")
        }

        p.btnAddMemory.setOnClickListener {
            val txt = p.etNewMemory.text.toString().trim()
            if (txt.isEmpty()) return@setOnClickListener
            memoryRepository.addOrUpdate("fact", txt, "manual")
            p.etNewMemory.setText("")
            refreshProfileScreen()
            showToast("Memory saved")
        }

        p.btnAddReminder.setOnClickListener {
            val txt = p.etNewReminder.text.toString().trim()
            if (txt.isEmpty()) return@setOnClickListener
            profileDataManager.addReminder(txt)
            p.etNewReminder.setText("")
            refreshProfileScreen()
            showToast("Reminder added")
        }

        p.btnAddRoutine.setOnClickListener {
            showAddRoutineDialog { refreshProfileScreen() }
        }

        p.btnProfileGoogleSignIn.setOnClickListener { launchAccountSignInOptions() }
        p.btnProfileSignOut.setOnClickListener {
            FirebaseBackend.signOut(this, prefs)
            refreshProfileScreen()
            showToast("Signed out")
        }
        p.btnProfileSelectFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        p.btnProfileSelfTest.setOnClickListener { runSelfTestAndShowDialog() }
        p.btnProfileClearAccount.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Reset Profile & Local Memories")
                .setMessage("Clear local profile fields and saved memories?")
                .setPositiveButton("Reset") { _, _ ->
                    uiScope.launch {
                        val user = FirebaseBackend.currentUser(this@MainActivity, prefs)
                        if (user != null) FirebaseBackend.deleteCurrentAccount(this@MainActivity, prefs)
                        prefs.firstName = ""
                        prefs.lastName = ""
                        prefs.alwaysRememberedMemory = ""
                        memoryRepository.clearAll()
                        refreshProfileScreen()
                        showToast("Profile & memories cleared")
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun refreshProfileScreen() {
        isSyncingProfileControls = true
        val p = binding.incProfile
        val fullName = listOf(prefs.firstName, prefs.lastName).filter { it.isNotBlank() }.joinToString(" ")
        p.tvProfileFullNameDisplay.text = fullName.ifBlank { "Yue Companion User" }
        p.etFirstName.setText(prefs.firstName)
        p.etLastName.setText(prefs.lastName)
        p.etProfileApiKey.setText(prefs.apiKey)
        p.etProfileSystemPrompt.setText(prefs.systemPrompt)
        p.etAlwaysRemembered.setText(prefs.alwaysRememberedMemory)

        p.spProfileVoice.setSelection(Prefs.SUPPORTED_VOICES.indexOf(prefs.voice).coerceAtLeast(0))
        p.spProfileModel.setSelection(Prefs.SUPPORTED_MODELS.indexOf(prefs.model).coerceAtLeast(0))
        p.spProfileAgentMode.setSelection(JarvisAgentMode.entries.indexOf(prefs.agentMode).coerceAtLeast(0))

        val photoFile = File(prefs.profilePhotoPath)
        if (prefs.profilePhotoPath.isNotBlank() && photoFile.exists()) {
            val bmp = BitmapFactory.decodeFile(photoFile.absolutePath)
            if (bmp != null) {
                p.ivProfilePhoto.setPadding(0, 0, 0, 0)
                p.ivProfilePhoto.imageTintList = null
                p.ivProfilePhoto.setImageBitmap(bmp)
                binding.incHome.btnHomeProfile.setPadding(0, 0, 0, 0)
                binding.incHome.btnHomeProfile.imageTintList = null
                binding.incHome.btnHomeProfile.setImageBitmap(bmp)
            }
        }

        val memories = memoryRepository.getAll()
        p.tvMemoryHeaderTitle.text = "Memory Editor & Saved (${memories.size})"
        p.boxMemoryList.removeAllViews()
        for (m in memories) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_yue_input)
                setPadding(20, 14, 16, 14)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 10
                layoutParams = lp
            }
            val tv = TextView(this).apply {
                text = "[${m.category}] ${m.content}"
                textSize = 12f
                setTextColor(prefs.themePreset.textPrimaryColor)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val del = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setPadding(16, 0, 4, 0)
                setTextColor(prefs.themePreset.textMutedColor)
                setOnClickListener {
                    memoryRepository.forgetMatching(m.content)
                    refreshProfileScreen()
                }
            }
            row.addView(tv)
            row.addView(del)
            p.boxMemoryList.addView(row)
        }

        val reminders = profileDataManager.getReminders()
        p.boxRemindersList.removeAllViews()
        for (r in reminders) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(4, 8, 4, 8)
            }
            val tv = TextView(this).apply {
                text = "${if (r.completed) "✓ " else "• "}${r.text}"
                textSize = 12.5f
                setTextColor(prefs.themePreset.textPrimaryColor)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    profileDataManager.completeMatchingReminder(r.text)
                    refreshProfileScreen()
                }
            }
            val del = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setPadding(16, 0, 4, 0)
                setTextColor(prefs.themePreset.textMutedColor)
                setOnClickListener {
                    profileDataManager.removeReminderById(r.id)
                    refreshProfileScreen()
                }
            }
            row.addView(tv)
            row.addView(del)
            p.boxRemindersList.addView(row)
        }

        val routines = profileDataManager.getRoutines()
        p.boxRoutinesList.removeAllViews()
        for (rt in routines) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_yue_input)
                setPadding(20, 14, 16, 14)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 8
                layoutParams = lp
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = rt.title
                textSize = 13f
                setTextColor(prefs.themePreset.textPrimaryColor)
            })
            info.addView(TextView(this).apply {
                text = rt.steps
                textSize = 11f
                setTextColor(prefs.themePreset.textSecondaryColor)
            })
            val runBtn = TextView(this).apply {
                text = "Run"
                textSize = 12f
                setPadding(14, 4, 14, 4)
                setTextColor(prefs.themePreset.orbCoreLight)
                setOnClickListener {
                    voiceSessionManager.sendTextTurn("Run my '${rt.title}' routine (${rt.steps}).")
                    navigateTo(ScreenId.CHAT)
                }
            }
            val delBtn = TextView(this).apply {
                text = "✕"
                textSize = 14f
                setPadding(10, 0, 4, 0)
                setTextColor(prefs.themePreset.textMutedColor)
                setOnClickListener {
                    profileDataManager.removeRoutineById(rt.id)
                    refreshProfileScreen()
                }
            }
            card.addView(info)
            card.addView(runBtn)
            card.addView(delBtn)
            p.boxRoutinesList.addView(card)
        }

        val user = FirebaseBackend.currentUser(this, prefs)
        if (user != null) {
            p.tvProfileAccountEmail.text = "Signed in: ${user.email ?: user.displayName ?: user.uid}"
            p.tvProfileSyncHint.text = "Cloud Sync: ${prefs.lastCloudSyncStatus}"
            p.btnProfileGoogleSignIn.visibility = View.GONE
            p.btnProfileSignOut.visibility = View.VISIBLE
        } else {
            p.tvProfileAccountEmail.text = "Local device storage active"
            p.tvProfileSyncHint.text = "Tap photo to update · Synced locally"
            p.btnProfileGoogleSignIn.visibility = View.VISIBLE
            p.btnProfileSignOut.visibility = View.GONE
        }
        p.tvProfileFolderStatus.text = if (memoryRepository.isLocalFolderConfigured()) {
            "Memory Folder: ${prefs.localMemoryFolderLabel}"
        } else {
            "Memory Folder: Not selected (optional)"
        }
        isSyncingProfileControls = false
    }

    // ── Settings Screen ──

    private fun setupSettingsScreen() {
        val s = binding.incSettings
        s.btnSettingsBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        s.rowSetVoiceSettings.setOnClickListener { navigateTo(ScreenId.PROFILE) }

        val swListener = CompoundButton.OnCheckedChangeListener { button, checked ->
            if (isSyncingSettingsSwitches) return@OnCheckedChangeListener
            when (button.id) {
                R.id.swSetHeyYue -> handleHeyYueToggle(checked)
                R.id.swSetBackgroundAssistant -> {
                    prefs.bubbleOnHeyYue = checked
                    prefs.callAssistantEnabled = checked
                }
                R.id.swSetV1VoiceMode -> prefs.v1MinimalVoiceMode = checked
                R.id.swSetSensitiveConfirm -> prefs.requireSensitiveConfirmation = checked
                R.id.swSetScreenReading -> handleScreenReadingToggle(checked)
                R.id.swSetScreenControl -> handleScreenControlToggle(checked)
                R.id.swSetNotifAccess -> handleNotificationAccessToggle()
                R.id.swSetCallAssistant -> prefs.callAssistantEnabled = checked
                R.id.swSetReducedMotion -> {
                    prefs.reducedMotion = checked
                    binding.incHome.jarvisOrbView.setReducedMotion(checked)
                    yueOrbController.setReducedMotion(checked)
                }
                R.id.swSetEnableVrm -> {
                    prefs.vrmEnabled = checked
                    if (!checked && prefs.homeVrmMode) {
                        prefs.homeVrmMode = false
                    }
                    vrmAvatarController.syncEnabledState(shouldShowInActiveContainer = false)
                    updateHomeAvatarViewMode()
                    refreshSettingsScreen()
                }
            }
        }

        s.swSetHeyYue.setOnCheckedChangeListener(swListener)
        s.swSetBackgroundAssistant.setOnCheckedChangeListener(swListener)
        s.swSetV1VoiceMode.setOnCheckedChangeListener(swListener)
        s.swSetSensitiveConfirm.setOnCheckedChangeListener(swListener)
        s.swSetScreenReading.setOnCheckedChangeListener(swListener)
        s.swSetScreenControl.setOnCheckedChangeListener(swListener)
        s.swSetNotifAccess.setOnCheckedChangeListener(swListener)
        s.swSetCallAssistant.setOnCheckedChangeListener(swListener)
        s.swSetReducedMotion.setOnCheckedChangeListener(swListener)
        s.swSetEnableVrm.setOnCheckedChangeListener(swListener)

        s.btnSetGrantMic.setOnClickListener {
            if (hasMicPermission()) showToast("Microphone permission already granted")
            else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        s.btnSetTestWake.setOnClickListener {
            if (!hasMicPermission()) {
                pendingMicAction = PendingMicAction.HEY_YUE_TOGGLE
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            if (!YueRuntime.wakeWordEngine.isModelReady()) {
                showToast("Installing ~37MB offline Hey Yue model…")
                YueRuntime.wakeWordEngine.prepareModelAsync { ok, msg ->
                    runOnUiThread {
                        showToast(msg)
                        if (ok && prefs.heyYueEnabled) {
                            YueAgentForegroundService.startForAssistant(this)
                        }
                        refreshSettingsScreen()
                    }
                }
            } else {
                YueRuntime.speakWakeGreetingAndActivateLive(bringUiForward = false)
                showToast(YueRuntime.buildWakeGreetingText())
            }
        }
        s.btnSetStopScreenReading.setOnClickListener {
            handleScreenReadingToggle(false)
            showToast("Screen sharing stopped")
        }
        s.btnSetReauthScreenReading.setOnClickListener {
            handleScreenReadingToggle(true)
        }
        s.btnSetOpenAccessibility.setOnClickListener {
            showToast("Enable 'Yue Screen Agent' in Accessibility Settings")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        s.btnSetConnectApps.setOnClickListener { showConnectAppsDialog() }

        s.btnThemeMidnight.setOnClickListener { applyThemePreset(YueThemePreset.MIDNIGHT) }
        s.btnThemeObsidian.setOnClickListener { applyThemePreset(YueThemePreset.OBSIDIAN) }
        s.btnThemeDusk.setOnClickListener { applyThemePreset(YueThemePreset.DUSK) }

        s.btnOrbLow.setOnClickListener { applyOrbProfile("low") }
        s.btnOrbBalanced.setOnClickListener { applyOrbProfile("balanced") }
        s.btnOrbHigh.setOnClickListener { applyOrbProfile("high") }

        s.btnSetTestBackend.setOnClickListener {
            prefs.backendServerUrl = s.etSetBackendUrl.text.toString()
            uiScope.launch {
                val res = ExternalBackendClient.checkHealth(prefs)
                latestBackendStatusText = res.label
                refreshSettingsScreen()
                showToast(res.label)
            }
        }
        s.btnSetOpenMonitor.setOnClickListener { navigateTo(ScreenId.MONITOR) }
        s.btnSetOpenLiveVrm.setOnClickListener { navigateTo(ScreenId.LIVE_MODEL) }
        s.btnSetOpenStudio.setOnClickListener { navigateTo(ScreenId.STUDIO) }
    }

    private fun refreshSettingsScreen() {
        isSyncingSettingsSwitches = true
        val s = binding.incSettings
        val lavender = ContextCompat.getColor(this, R.color.accent_lavender)
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val muted = prefs.themePreset.textMutedColor

        s.setVoiceSummary.text = "${prefs.voice} · ${prefs.agentMode.title}"

        // Separate Saved User Preference (switch) from Live Android Permission & Wake AI State
        val micGranted = hasMicPermission()
        val wakeState = YueRuntime.wakeWordEngine.state
        val modelReady = YueRuntime.wakeWordEngine.isModelReady()
        s.swSetHeyYue.isChecked = prefs.heyYueEnabled
        s.tvSetHeyYueStatus.text = when {
            prefs.heyYueEnabled && !micGranted ->
                "Status: Microphone permission required"
            prefs.heyYueEnabled && wakeState == WakeWordState.LISTENING ->
                "Status: Active offline ('Hey Yue' ~37MB AI listening in background)"
            prefs.heyYueEnabled && wakeState == WakeWordState.PREPARING_MODEL ->
                "Status: Installing ~37MB offline voice AI…"
            prefs.heyYueEnabled && wakeState == WakeWordState.PAUSED_FOR_LIVE ->
                "Status: Standby (paused while Gemini Live mic active)"
            prefs.heyYueEnabled && YueAgentForegroundService.isAssistantForegroundActive ->
                "Status: Background assistant active (${YueRuntime.wakeWordEngine.statusDetail})"
            prefs.heyYueEnabled ->
                "Status: Permission granted (starting wake service)"
            modelReady ->
                "Status: Off (~37MB offline voice AI ready)"
            else -> "Status: Off"
        }
        s.tvSetHeyYueStatus.setTextColor(
            when {
                prefs.heyYueEnabled && micGranted -> lavender
                prefs.heyYueEnabled -> amber
                else -> muted
            }
        )
        s.btnSetTestWake.text = if (modelReady) "Test Wake" else "Install AI"

        s.swSetBackgroundAssistant.isChecked = prefs.bubbleOnHeyYue
        s.swSetV1VoiceMode.isChecked = prefs.v1MinimalVoiceMode
        s.swSetSensitiveConfirm.isChecked = prefs.requireSensitiveConfirmation

        // Screen Reading: saved preference vs MediaProjection live session
        val srState = ScreenCaptureManager.sessionState(prefs)
        s.swSetScreenReading.isChecked = prefs.screenReadingEnabled
        when (srState) {
            ScreenReadingSessionState.SESSION_ACTIVE -> {
                s.tvSetScreenReadingStatus.text = "Status: Capture session active (continuous)"
                s.tvSetScreenReadingStatus.setTextColor(lavender)
                s.btnSetStopScreenReading.visibility = View.VISIBLE
                s.btnSetReauthScreenReading.visibility = View.GONE
            }
            ScreenReadingSessionState.PERMISSION_REQUIRED_AFTER_RESTART -> {
                s.tvSetScreenReadingStatus.text =
                    "Status: Capture session inactive — Android 14+ requires fresh capture consent after restart"
                s.tvSetScreenReadingStatus.setTextColor(amber)
                s.btnSetStopScreenReading.visibility = View.GONE
                s.btnSetReauthScreenReading.visibility = View.VISIBLE
            }
            ScreenReadingSessionState.OFF -> {
                s.tvSetScreenReadingStatus.text = "Status: Off"
                s.tvSetScreenReadingStatus.setTextColor(muted)
                s.btnSetStopScreenReading.visibility = View.GONE
                s.btnSetReauthScreenReading.visibility = View.GONE
            }
        }

        // Screen Control: reconcile saved preference vs actual Android Accessibility state
        val accReconciled = YueAccessibilityService.reconcileState(this, prefs)
        val batteryExempt = YueAccessibilityService.isIgnoringBatteryOptimizations(this)
        val batteryHint = if (!batteryExempt && accReconciled != YueAccessibilityService.Companion.ConnectionStatus.OFF) {
            " (Battery Opt active: exempt Yue if OS stops service)"
        } else ""
        s.swSetScreenControl.isChecked = prefs.screenControlEnabled
        when (accReconciled) {
            YueAccessibilityService.Companion.ConnectionStatus.CONNECTED -> {
                s.tvSetScreenControlStatus.text = "Status: Permission available & Connected$batteryHint"
                s.tvSetScreenControlStatus.setTextColor(lavender)
                s.btnSetOpenAccessibility.visibility = View.GONE
            }
            YueAccessibilityService.Companion.ConnectionStatus.OS_ENABLED_BINDING_PENDING -> {
                s.tvSetScreenControlStatus.text =
                    "Status: Enabled in Android Settings (binding pending — toggle OFF/ON if unresponsive)$batteryHint"
                s.tvSetScreenControlStatus.setTextColor(amber)
                s.btnSetOpenAccessibility.visibility = View.VISIBLE
            }
            YueAccessibilityService.Companion.ConnectionStatus.DISABLED_BY_ANDROID -> {
                s.tvSetScreenControlStatus.text =
                    "Status: Turned OFF by Android — tap Open Settings & re-enable 'Yue Screen Agent'"
                s.tvSetScreenControlStatus.setTextColor(amber)
                s.btnSetOpenAccessibility.visibility = View.VISIBLE
            }
            YueAccessibilityService.Companion.ConnectionStatus.OFF -> {
                s.tvSetScreenControlStatus.text = "Status: Off"
                s.tvSetScreenControlStatus.setTextColor(muted)
                s.btnSetOpenAccessibility.visibility = View.GONE
            }
        }

        val notifOn = YueNotificationListener.isEnabled(this)
        s.swSetNotifAccess.isChecked = notifOn
        s.tvSetNotifStatus.text = if (notifOn) {
            "Status: Connected (real playback & notification metadata active)"
        } else {
            "Status: Permission required (optional for MediaSession track verification)"
        }
        s.tvSetNotifStatus.setTextColor(if (notifOn) lavender else muted)

        s.swSetCallAssistant.isChecked = prefs.callAssistantEnabled
        s.swSetReducedMotion.isChecked = prefs.reducedMotion
        s.swSetEnableVrm.isChecked = prefs.vrmEnabled

        s.etSetBackendUrl.setText(prefs.backendServerUrl)
        val keyStatus = if (prefs.apiKey.isBlank()) "API Key Missing" else "Gemini Ready"
        s.setAiSummary.text = "${prefs.model.removePrefix("models/")} · $keyStatus"
        s.setWsDiag.text = "WebSocket: ${voiceSessionManager.getLastWsStatus()} · $latestBackendStatusText"
        s.setVrmAvail.text = vrmAvatarController.lastTelemetrySummary

        updateThemeButtonsHighlight()
        updateOrbProfileHighlight()
        isSyncingSettingsSwitches = false
    }

    // ── Live Model (3D VRM) Screen ──

    private fun setupLiveModelScreen() {
        val l = binding.incLiveModel
        l.btnLiveBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        l.btnLiveLoadVrm.setOnClickListener { vrmPickerLauncher.launch(arrayOf("*/*")) }
        l.btnLiveCamToggle.setOnClickListener {
            currentCameraMode = when (currentCameraMode) {
                "upper" -> "full"
                "full" -> "face"
                else -> "upper"
            }
            val label = when (currentCameraMode) {
                "full" -> "Full Body · VRM"
                "face" -> "Face Close-up · VRM"
                else -> "Upper Body · VRM"
            }
            l.liveCameraBadge.text = label
            vrmAvatarController.setCameraMode(currentCameraMode)
        }
        l.btnLiveMic.setOnClickListener { handleMicButtonTap() }
        l.btnLiveModelSessionToggle.setOnClickListener { handleLiveSessionToggleClick() }
        l.btnLiveEnd.setOnClickListener {
            voiceSessionManager.endLiveSession()
            navigateTo(ScreenId.HOME)
        }
        l.btnLiveRestartAvatar.setOnClickListener {
            vrmAvatarController.restartAvatar()
            showToast("Restarting 3D Avatar...")
        }

        val emoButtons = mapOf(
            l.btnEmoCalm to YueEmotion.CALM,
            l.btnEmoHappy to YueEmotion.HAPPY,
            l.btnEmoCurious to YueEmotion.CURIOUS,
            l.btnEmoSurprised to YueEmotion.SURPRISED,
            l.btnEmoThinking to YueEmotion.THINKING,
            l.btnEmoConfident to YueEmotion.CONFIDENT,
            l.btnEmoExcited to YueEmotion.EXCITED,
            l.btnEmoSad to YueEmotion.SAD
        )
        for ((btn, emo) in emoButtons) {
            btn.setOnClickListener {
                currentEmotion = emo
                vrmAvatarController.setEmotion(emo)
                l.liveAnimStateBadge.text = "${emo.label} · $currentAnimLabel"
                showToast("Expression: ${emo.label}")
            }
        }
    }

    // ── 3D Model Studio Screen ──

    private fun setupStudioScreen() {
        val st = binding.incStudio
        st.btnStudioBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        st.btnStudioImportVrm.setOnClickListener { vrmPickerLauncher.launch(arrayOf("*/*")) }
        st.btnStudioResetVrm.setOnClickListener {
            vrmAvatarController.switchToDefaultModel()
            refreshStudioScreen()
            showToast("Switched to Default Yue VRM")
        }

        st.btnQualAuto.setOnClickListener { setStudioVrmQuality(VrmQuality.AUTOMATIC) }
        st.btnQualLow.setOnClickListener { setStudioVrmQuality(VrmQuality.LOW) }
        st.btnQualBalanced.setOnClickListener { setStudioVrmQuality(VrmQuality.MEDIUM) }
        st.btnQualHigh.setOnClickListener { setStudioVrmQuality(VrmQuality.HIGH) }

        st.btnClipIdle.setOnClickListener { triggerStudioClip("idle_breathing", "Idle Breathing", false) }
        st.btnClipListen.setOnClickListener { triggerStudioClip("listening_attentive", "Listening Attentive", true) }
        st.btnClipThink.setOnClickListener { triggerStudioClip("thinking_ponder", "Thinking Ponder", true) }
        st.btnClipSpeak.setOnClickListener { triggerStudioClip("speaking_expressive", "Speaking Expressive", true) }
        st.btnClipNod.setOnClickListener { triggerStudioClip("head_nod", "Head Nod", false) }
        st.btnClipWave.setOnClickListener { triggerStudioClip("friendly_wave", "Friendly Wave", false) }
        st.btnClipConfident.setOnClickListener { triggerStudioClip("confident_pose", "Confident Pose", true) }
        st.btnClipDance.setOnClickListener { triggerStudioClip("lonely_dance", "Lonely Dance Clip", true) }
    }

    private fun setStudioVrmQuality(q: VrmQuality) {
        prefs.vrmQuality = q
        vrmAvatarController.applyQuality(q)
        refreshStudioScreen()
        showToast("Avatar quality: ${q.displayLabel}")
    }

    private fun triggerStudioClip(clipId: String, label: String, lockManual: Boolean) {
        currentAnimLabel = label
        binding.incStudio.tvActiveAnimLabel.text = label
        vrmAvatarController.playMotionClip(clipId, lockManual)
    }

    private fun refreshStudioScreen() {
        val st = binding.incStudio
        val q = prefs.vrmQuality
        val buttons = mapOf(
            VrmQuality.AUTOMATIC to st.btnQualAuto,
            VrmQuality.LOW to st.btnQualLow,
            VrmQuality.MEDIUM to st.btnQualBalanced,
            VrmQuality.HIGH to st.btnQualHigh
        )
        for ((quality, btn) in buttons) {
            val active = quality == q
            btn.setBackgroundResource(if (active) R.drawable.bg_quality_card_selected else R.drawable.bg_quality_card)
            btn.setTextColor(if (active) prefs.themePreset.textPrimaryColor else prefs.themePreset.textSecondaryColor)
        }
        refreshVrmUiMetadata()
    }

    private fun refreshVrmUiMetadata() {
        val t = vrmAvatarController.latestTelemetry
        binding.incStudio.studioModelMeta.text =
            "${t.avatarName} · ${t.activeProfile} · ${t.liveFps} FPS"
        binding.incLiveModel.liveAnimStateBadge.text = "${currentEmotion.label} · ${t.activeClip}"
    }

    private fun updateVrmCrashUi(crashed: Boolean, msg: String?) {
        val reason = msg ?: "WebGL renderer paused"
        binding.incHome.homeVrmCrashCard.visibility = if (crashed && prefs.homeVrmMode) View.VISIBLE else View.GONE
        binding.incHome.tvHomeVrmCrashMsg.text = "3D Avatar paused ($reason).\nGemini Live voice & chat stay active."
        binding.incLiveModel.liveVrmCrashCard.visibility = if (crashed) View.VISIBLE else View.GONE
        binding.incLiveModel.tvLiveVrmCrashMsg.text = "3D Avatar paused ($reason).\nGemini Live voice & audio stay active."
        if (crashed) {
            showToast("Avatar paused — voice still operational")
        }
    }

    // ── System & Orb Monitor Screen ──

    private fun setupMonitorScreen() {
        val m = binding.incMonitor
        m.btnMonitorBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        m.btnMonitorRefresh.setOnClickListener {
            if (prefs.apiKey.isNotBlank()) {
                Thread {
                    GeminiModelCatalog.discoverModels(prefs.apiKey, forceRefresh = true)
                    runOnUiThread { if (!isDestroyed) refreshMonitorScreen() }
                }.start()
            }
            refreshMonitorScreen()
            showToast("Telemetry refreshed")
        }
        m.btnMonitorRestartVrm.setOnClickListener {
            vrmAvatarController.restartAvatar()
            refreshMonitorScreen()
            showToast("Restarted VRM engine")
        }
        m.btnMonitorClearLogs.setOnClickListener {
            prefs.clearCrashReports()
            prefs.clearActionLogs()
            refreshMonitorScreen()
            showToast("Logs cleared")
        }
    }

    private fun refreshMonitorScreen() {
        val m = binding.incMonitor
        val fps = if (prefs.homeVrmMode && vrmAvatarController.isReady()) {
            vrmAvatarController.latestTelemetry.liveFps
        } else {
            binding.incHome.jarvisOrbView.currentFps
        }
        val cap = DeviceCapability.inspect(
            this,
            vrmAvatarController.maxWebGlTextureSize,
            vrmAvatarController.gpuRendererName
        )
        m.tvMonFps.text = fps.toString()
        m.tvMonRam.text = "${cap.availableRamMb} MB"
        m.tvMonitorDiagnostics.text = buildDiagnosticsReport()
    }

    // ── Gallery & About Screens ──

    private fun setupGalleryScreen() {
        binding.incGallery.btnGalleryBack.setOnClickListener { navigateTo(ScreenId.HOME) }
        binding.incGallery.btnGalleryImport.setOnClickListener { galleryImportLauncher.launch(arrayOf("*/*")) }
    }

    private fun importGalleryMedia(uri: Uri) {
        val docName = DocumentFile.fromSingleUri(this, uri)?.name ?: "Imported_Asset"
        if (docName.endsWith(".vrm", ignoreCase = true) || docName.endsWith(".glb", ignoreCase = true)) {
            importCustomVrm(uri)
        }
        val arr = try { JSONArray(prefs.galleryJson) } catch (_: Exception) { JSONArray() }
        arr.put(
            JSONObject()
                .put("id", "g-${System.currentTimeMillis()}")
                .put("title", docName)
                .put("subtitle", "Imported ${nowTime()}")
                .put("uri", uri.toString())
        )
        prefs.galleryJson = arr.toString()
        renderGalleryScreen()
        showToast("Added $docName to Gallery")
    }

    private fun renderGalleryScreen() {
        val box = binding.incGallery.galleryList
        box.removeAllViews()

        val items = mutableListOf<GalleryMediaItem>()
        items.add(
            GalleryMediaItem(
                id = "default-vrm",
                title = "Yue Default 3D VRM",
                type = "VRM 1.0",
                uriOrMeta = "sample_avatar.vrm",
                subtitle = "Bundled · 18 blendshapes · Modular Motion Engine"
            )
        )
        if (prefs.useCustomVrm && prefs.customVrmName.isNotBlank()) {
            items.add(
                GalleryMediaItem(
                    id = "custom-vrm",
                    title = prefs.customVrmName,
                    type = "Custom VRM",
                    uriOrMeta = "custom_avatar.vrm",
                    subtitle = "Active custom avatar"
                )
            )
        }
        try {
            val arr = JSONArray(prefs.galleryJson)
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.optJSONObject(i) ?: continue
                items.add(
                    GalleryMediaItem(
                        id = obj.optString("id"),
                        title = obj.optString("title"),
                        type = "Imported",
                        uriOrMeta = obj.optString("uri"),
                        subtitle = obj.optString("subtitle")
                    )
                )
            }
        } catch (_: Exception) {
        }

        for (item in items) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_yue_surface_card)
                setPadding(24, 20, 20, 20)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 12
                layoutParams = lp
            }
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            info.addView(TextView(this).apply {
                text = item.title
                textSize = 14f
                setTextColor(prefs.themePreset.textPrimaryColor)
            })
            info.addView(TextView(this).apply {
                text = "${item.type} · ${item.subtitle}"
                textSize = 11.5f
                setTextColor(prefs.themePreset.textSecondaryColor)
            })
            val openBtn = Button(this).apply {
                text = "Open"
                textSize = 11.5f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_yue_btn_violet)
                setPadding(24, 6, 24, 6)
                setOnClickListener { navigateTo(ScreenId.LIVE_MODEL) }
            }
            card.addView(info)
            card.addView(openBtn)
            box.addView(card)
        }
    }

    private fun setupAboutScreen() {
        binding.incAbout.btnAboutBack.setOnClickListener { navigateTo(ScreenId.HOME) }
    }

    private fun refreshAllScreens() {
        refreshProfileScreen()
        refreshSettingsScreen()
        refreshStudioScreen()
        renderChatLists()
    }

    // ── Theme & Orb Profile ──

    private fun applyThemePreset(preset: YueThemePreset) {
        prefs.themePreset = preset
        binding.yueRoot.setBackgroundColor(preset.bgTopColor)
        binding.incHome.homeRoot.setBackgroundColor(preset.bgTopColor)
        binding.incChat.chatRoot.setBackgroundColor(preset.bgTopColor)
        binding.incHome.jarvisOrbView.setThemePreset(preset)
        binding.incHome.yueWaveformView.setThemePreset(preset)
        binding.incLiveModel.liveWaveformView.setThemePreset(preset)
        binding.incHome.tvHomeBrandTitle.setTextColor(preset.textPrimaryColor)
        binding.incHome.homeStatusText.setTextColor(preset.textSecondaryColor)
        binding.incHome.homeSpeechText.setTextColor(preset.textPrimaryColor)
        updateThemeButtonsHighlight()
        updateDrawerHighlight(activeScreen)
        renderChatLists()
    }

    private fun updateThemeButtonsHighlight() {
        val s = binding.incSettings
        val p = prefs.themePreset
        val map = mapOf(
            YueThemePreset.MIDNIGHT to s.btnThemeMidnight,
            YueThemePreset.OBSIDIAN to s.btnThemeObsidian,
            YueThemePreset.DUSK to s.btnThemeDusk
        )
        for ((preset, btn) in map) {
            val active = preset == p
            btn.setBackgroundResource(if (active) R.drawable.bg_quality_card_selected else R.drawable.bg_quality_card)
            btn.setTextColor(if (active) p.textPrimaryColor else p.textSecondaryColor)
        }
    }

    private fun applyOrbProfile(profile: String) {
        val norm = profile.lowercase(Locale.US)
        prefs.orbProfile = norm
        binding.incHome.jarvisOrbView.setOrbProfile(norm)
        yueOrbController.setProfile(norm)
        binding.incSettings.tvOrbPerfNote.text = when (norm) {
            "low" -> "Low · 30fps battery saver"
            "high" -> "High · 60fps volumetric"
            else -> "Balanced · 45fps cap"
        }
        updateOrbProfileHighlight()
    }

    private fun updateOrbProfileHighlight() {
        val s = binding.incSettings
        val cur = prefs.orbProfile
        val map = mapOf(
            "low" to s.btnOrbLow,
            "balanced" to s.btnOrbBalanced,
            "high" to s.btnOrbHigh
        )
        for ((key, btn) in map) {
            val active = key == cur
            btn.setBackgroundResource(if (active) R.drawable.bg_quality_card_selected else R.drawable.bg_quality_card)
            btn.setTextColor(if (active) prefs.themePreset.textPrimaryColor else prefs.themePreset.textSecondaryColor)
        }
    }

    // ── VoiceSessionManager.Callback (10-State Machine + Lip Sync + Emotion Sync) ──

    override fun onStateChanged(state: VoiceSessionState, statusMessage: String?) {
        runOnUiThread {
            updateVoiceUiState(state, statusMessage)
            vrmAvatarController.setSessionState(state)
            if (activeScreen == ScreenId.SETTINGS) refreshSettingsScreen()
        }
    }

    override fun onLipSyncFrame(frame: LipSyncFrame) {
        pendingLipSync = frame
        if (!frame.isSpeaking) {
            pendingMicLevel = 0f
        }
        if (isActivityPaused.get()) return
        dispatchAudioLevelsCoalesced()
    }

    override fun onMicInputLevel(level: Float) {
        pendingMicLevel = level
        if (isActivityPaused.get()) return
        dispatchAudioLevelsCoalesced()
    }

    private fun dispatchAudioLevelsCoalesced() {
        if (levelDispatchPending.compareAndSet(false, true)) {
            mainHandler.post {
                levelDispatchPending.set(false)
                if (isActivityPaused.get()) return@post
                val st = voiceSessionManager.currentState
                val lip = pendingLipSync
                val visualLevel = when (st) {
                    VoiceSessionState.YUE_SPEAKING -> lip.rms
                    VoiceSessionState.LISTENING, VoiceSessionState.USER_SPEAKING -> pendingMicLevel
                    else -> 0f
                }
                val activeWave = st == VoiceSessionState.LISTENING ||
                    st == VoiceSessionState.USER_SPEAKING ||
                    st == VoiceSessionState.YUE_SPEAKING

                binding.incHome.jarvisOrbView.setVoiceLevel(visualLevel)
                yueOrbController.setAudioLevel(visualLevel)
                binding.incHome.yueWaveformView.setVoiceState(visualLevel, activeWave)
                binding.incLiveModel.liveWaveformView.setVoiceState(visualLevel, activeWave)
                vrmAvatarController.setLipSyncFrame(lip)
            }
        }
    }

    override fun onEmotionChanged(emotion: YueEmotion) {
        runOnUiThread {
            currentEmotion = emotion
            vrmAvatarController.setEmotion(emotion)
            binding.incHome.indAnimState.text = "Anim: ${emotion.label}"
            binding.incLiveModel.liveAnimStateBadge.text = "${emotion.label} · $currentAnimLabel"
        }
    }

    override fun onInputTranscript(text: String) {
        runOnUiThread {
            currentUserTurn.append(text)
            renderChatLists()
        }
    }

    override fun onOutputTranscript(text: String) {
        runOnUiThread {
            if (currentUserTurn.isNotEmpty()) {
                val u = currentUserTurn.toString().trim()
                appendChatMessage(ChatMessage.Sender.USER, u)
                val saved = memoryRepository.ingestUserUtterance(u, "voice")
                if (saved.isNotEmpty()) {
                    appendChatMessage(ChatMessage.Sender.SYSTEM, "Memory saved: ${saved.joinToString { it.content }}")
                }
                currentUserTurn.clear()
            }
            currentYueTurn.append(text)
            val preview = YueResponseSanitizer.sanitizeOutputText(
                currentYueTurn.toString(),
                YueRuntime.resolveUserFirstName()
            )
            binding.incHome.homeSpeechText.text = preview.ifBlank { currentYueTurn.toString().trim() }
            renderChatLists()
        }
    }

    override fun onTurnComplete() {
        runOnUiThread {
            binding.incChat.chatToolBanner.visibility = View.GONE
            val u = currentUserTurn.toString().trim()
            val y = YueResponseSanitizer.sanitizeOutputText(
                currentYueTurn.toString(),
                YueRuntime.resolveUserFirstName()
            )
            if (u.isNotEmpty()) {
                appendChatMessage(ChatMessage.Sender.USER, u)
                val saved = memoryRepository.ingestUserUtterance(u, "voice")
                if (saved.isNotEmpty()) {
                    appendChatMessage(ChatMessage.Sender.SYSTEM, "Memory saved: ${saved.joinToString { it.content }}")
                }
                currentUserTurn.clear()
            }
            if (y.isNotEmpty()) {
                appendChatMessage(ChatMessage.Sender.YUE, y, toolBadge = "Gemini Live Voice")
                currentYueTurn.clear()
            } else {
                currentYueTurn.clear()
            }
            if (u.isNotEmpty() || y.isNotEmpty()) {
                memoryRepository.logConversationTurn(u, y)
            }
            renderChatLists()
        }
    }

    override fun onInterrupted() {
        runOnUiThread {
            if (currentYueTurn.isNotEmpty()) {
                appendChatMessage(ChatMessage.Sender.YUE, "${currentYueTurn.toString().trim()} [interrupted]")
                currentYueTurn.clear()
            }
            renderChatLists()
        }
    }

    override fun onSessionError(message: String) {
        runOnUiThread {
            appendChatMessage(ChatMessage.Sender.SYSTEM, "Gemini Live Error: $message", isError = true)
            binding.incChat.chatToolBanner.visibility = View.VISIBLE
            binding.incChat.chatToolBannerText.text = "Connection error: $message"
            binding.incChat.btnChatRetry.visibility = View.VISIBLE
            showToast("Live Voice Error: $message")
        }
    }

    private fun updateVoiceUiState(state: VoiceSessionState, customMsg: String?) {
        val h = binding.incHome
        val l = binding.incLiveModel
        val c = binding.incChat
        val preset = prefs.themePreset

        h.jarvisOrbView.setSessionState(state)
        yueOrbController.setSessionState(state)

        val statusLabel = when (state) {
            VoiceSessionState.IDLE -> getString(R.string.status_idle)
            VoiceSessionState.WAKE_WORD_DETECTED -> customMsg ?: "Wake detected · Connecting…"
            VoiceSessionState.CONNECTING -> getString(R.string.status_connecting)
            VoiceSessionState.CONNECTED -> customMsg ?: getString(R.string.status_connected)
            VoiceSessionState.LISTENING -> getString(R.string.status_ready)
            VoiceSessionState.USER_SPEAKING -> getString(R.string.status_user_speaking)
            VoiceSessionState.PROCESSING -> customMsg ?: getString(R.string.status_processing)
            VoiceSessionState.YUE_SPEAKING -> getString(R.string.status_speaking)
            VoiceSessionState.RECONNECTING -> customMsg ?: getString(R.string.status_reconnecting)
            VoiceSessionState.STOPPING -> getString(R.string.status_stopping)
            VoiceSessionState.ERROR -> customMsg ?: "Connection error — tap Start Live Session"
        }

        h.homeStatusText.text = statusLabel
        l.liveVoiceStatusText.text = statusLabel
        c.chatStatusSub.text = "Live: $statusLabel"

        val liveOn = voiceSessionManager.isLiveSessionOn()
        val micStreaming = voiceSessionManager.isMicStreaming()
        val activeWave = state == VoiceSessionState.LISTENING ||
            state == VoiceSessionState.USER_SPEAKING ||
            state == VoiceSessionState.YUE_SPEAKING

        h.yueWaveformView.setVoiceState(pendingMicLevel, activeWave)
        l.liveWaveformView.setVoiceState(pendingMicLevel, activeWave)
        h.homeMicHalo.visibility = if (state == VoiceSessionState.LISTENING || state == VoiceSessionState.USER_SPEAKING) {
            View.VISIBLE
        } else {
            View.INVISIBLE
        }

        // Prominent Start / End Live Session toggle buttons
        val toggleRes = if (liveOn) R.drawable.bg_yue_btn_danger else R.drawable.bg_yue_btn_violet
        val toggleText = if (liveOn) getString(R.string.btn_end_live_session) else getString(R.string.btn_start_live_session)
        h.btnLiveSessionToggle.setBackgroundResource(toggleRes)
        h.btnLiveSessionToggle.text = toggleText
        l.btnLiveModelSessionToggle.setBackgroundResource(toggleRes)
        l.btnLiveModelSessionToggle.text = toggleText
        c.btnChatLiveToggle.setBackgroundResource(toggleRes)
        c.btnChatLiveToggle.text = if (liveOn) "End Live" else "Start Live"

        // Mic button indicates mute/unmute (never push-to-talk)
        if (micStreaming) {
            h.btnHomeMic.setImageResource(R.drawable.ic_mic)
            h.btnHomeMic.setBackgroundResource(R.drawable.bg_yue_btn_violet)
            l.btnLiveMic.setImageResource(R.drawable.ic_mic)
        } else {
            h.btnHomeMic.setImageResource(R.drawable.ic_mic_off)
            h.btnHomeMic.setBackgroundResource(R.drawable.bg_yue_glass_circle)
            l.btnLiveMic.setImageResource(R.drawable.ic_mic_off)
        }

        val dotColor = when (state) {
            VoiceSessionState.IDLE, VoiceSessionState.STOPPING -> preset.textMutedColor
            VoiceSessionState.CONNECTING, VoiceSessionState.RECONNECTING -> ContextCompat.getColor(this, R.color.accent_amber)
            VoiceSessionState.ERROR -> ContextCompat.getColor(this, R.color.accent_red)
            VoiceSessionState.USER_SPEAKING, VoiceSessionState.YUE_SPEAKING -> preset.orbCoreLight
            else -> preset.accentColor
        }
        h.homeStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)

        // Update 6 Live Session Telemetry Indicators (Part 8)
        h.liveIndicatorsStrip.visibility = if (liveOn || state == VoiceSessionState.ERROR) View.VISIBLE else View.GONE
        h.indConnection.text = when {
            state == VoiceSessionState.ERROR -> "WS: Error"
            state == VoiceSessionState.RECONNECTING -> "WS: Reconnecting"
            state == VoiceSessionState.CONNECTING -> "WS: Connecting"
            voiceSessionManager.isWebSocketReady() -> "WS: Connected"
            else -> "WS: Idle"
        }
        h.indListening.text = if (state == VoiceSessionState.LISTENING || state == VoiceSessionState.USER_SPEAKING) {
            "Listening: ON"
        } else {
            "Listening: Standby"
        }
        h.indUserSpeaking.text = if (state == VoiceSessionState.USER_SPEAKING) "User: Speaking" else "User: Quiet"
        h.indYueSpeaking.text = if (state == VoiceSessionState.YUE_SPEAKING) "Yue: Speaking" else "Yue: Idle"
        h.indAnimState.text = "Anim: ${currentEmotion.label}"
        h.indMicStatus.text = when {
            !liveOn -> "Mic: Off"
            voiceSessionManager.isMicMuted() -> "Mic: Muted"
            micStreaming -> "Mic: Active"
            else -> "Mic: Standby"
        }
    }

    // ── Phone Agent Tools & Permissions ──

    private fun executeToolAndLog(name: String, args: JSONObject): String {
        return YueRuntime.executeToolUnified(name, args)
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

    private fun handleScreenReadingToggle(enable: Boolean) {
        prefs.screenReadingEnabled = enable
        if (enable) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureConsentLauncher.launch(mpm.createScreenCaptureIntent())
        } else {
            ScreenCaptureManager.stopProjectionSession()
            YueAgentForegroundService.stopProjectionOnly(this)
            refreshSettingsScreen()
        }
    }

    private fun handleScreenControlToggle(enable: Boolean) {
        prefs.screenControlEnabled = enable
        val active = YueAccessibilityService.isEnabled(this)
        val bound = YueAccessibilityService.instance != null
        if (enable && (!active || !bound)) {
            showToast("Enable 'Yue Screen Agent' in Accessibility Settings")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } else if (!enable && active) {
            showToast("Disable 'Yue Screen Agent' in Accessibility Settings")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        refreshSettingsScreen()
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
            YueRuntime.wakeWordEngine.stopListening()
            if (!prefs.screenReadingEnabled && !voiceSessionManager.isLiveSessionOn()) {
                YueAgentForegroundService.stop(this)
            }
            showToast("Hey Yue wake listener turned Off")
            refreshSettingsScreen()
        }
    }

    private fun enableHeyYueAssistant() {
        ensureNotificationPermissionIfNeeded()
        prefs.heyYueEnabled = true
        YueAgentForegroundService.startForAssistant(this)
        showToast("Hey Yue wake listener active (offline ~37MB AI)")
        refreshSettingsScreen()
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleNotificationAccessToggle() {
        showToast("Enable 'Yue Notification & Media Reader' in Notification Access")
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun showQuickVisionAndMusicMenu() {
        val options = arrayOf(
            "Analyze Screen Now (OCR & Visible UI)",
            "Check Music Playback Status",
            "Connect Apps, Gmail & Webhooks",
            "Import Custom 3D .VRM Model",
            "Run Self Test Diagnostics"
        )
        AlertDialog.Builder(this)
            .setTitle("Yue Device Actions")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        if (ScreenCaptureManager.sessionState(prefs) != ScreenReadingSessionState.SESSION_ACTIVE) {
                            handleScreenReadingToggle(true)
                        } else {
                            Thread {
                                val res = ScreenCaptureManager.captureAndAnalyze(
                                    this,
                                    prefs,
                                    "Summarize what is currently on my screen."
                                )
                                runOnUiThread {
                                    appendChatMessage(ChatMessage.Sender.YUE, res.toolResponse.take(600), toolBadge = "Screen Vision")
                                    navigateTo(ScreenId.CHAT)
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
                            runOnUiThread { showToast(res.toolResponse) }
                        }.start()
                    }
                    2 -> showConnectAppsDialog()
                    3 -> vrmPickerLauncher.launch(arrayOf("*/*"))
                    4 -> runSelfTestAndShowDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun saveSelectedProfilePhoto(uri: Uri) {
        try {
            val dest = File(filesDir, "profile_avatar.jpg")
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            }
            prefs.profilePhotoPath = dest.absolutePath
            refreshProfileScreen()
            showToast("Profile photo updated")
        } catch (e: Exception) {
            showToast("Photo error: ${e.message}")
        }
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

    private fun buildDiagnosticsReport(): String {
        val diag = voiceSessionManager.getAudioDiagnostics()
        val (wsSent, wsRecv) = voiceSessionManager.getWsCounters()
        val orb = binding.incHome.jarvisOrbView
        val vrm = vrmAvatarController.latestTelemetry
        val cap = DeviceCapability.inspect(
            this,
            vrmAvatarController.maxWebGlTextureSize,
            vrmAvatarController.gpuRendererName
        )
        val rttMs = PipelineMetricsTracker.getStageLatency("gemini_rtt")
        val batteryExempt = YueAccessibilityService.isIgnoringBatteryOptimizations(this)
        return buildString {
            appendLine("=== YUE 2.2 (v5.3.0) DEVICE DIAGNOSTICS ===")
            appendLine("Device      : ${cap.deviceModel} | ${cap.androidVersion}")
            appendLine("CPU / GPU   : ${cap.cpuSummary} | GPU=${cap.gpuRenderer} (MaxTex=${cap.maxWebGlTextureSize})")
            appendLine("Memory      : ${cap.availableRamMb}/${cap.totalRamMb} MB free | AppRAM=${cap.appRamMb} MB (${cap.tier.label}, ${cap.thermalLabel})")
            appendLine("Render FPS  : Orb=${orb.currentFps} FPS (Avg=${orb.avgFps}, Drops=${orb.frameDrops}) | VRM=${vrm.liveFps} FPS (Avg=${vrm.avgFps}, Drops=${vrm.frameDrops})")
            appendLine("VRM Perf    : ${vrmAvatarController.lastTelemetrySummary} | Tris=${vrm.triangles} Draws=${vrm.drawCalls}")
            appendLine("Net / Timing: GeminiRTT=${if (rttMs >= 0) "${rttMs}ms" else "Tap Refresh"} | ${PipelineMetricsTracker.formatSummary()}")
            appendLine("Gemini Live : ${voiceSessionManager.getLastWsStatus()} | State=${voiceSessionManager.currentState} (Tx=$wsSent Rx=$wsRecv)")
            appendLine("Models      : Live=${prefs.model.removePrefix("models/")} | Text=${prefs.textModel.removePrefix("models/")} | Voice=${prefs.voice} | Key=${Prefs.maskSecret(prefs.apiKey)}")
            appendLine("Wake Engine : ${YueRuntime.wakeWordEngine.state} (${YueRuntime.wakeWordEngine.statusDetail})")
            appendLine("Audio I/O   : In=${diag.inputSampleRateHz}Hz(${diag.activeMicSource}, Focus=${diag.audioFocusState}, Muted=${diag.isMicMuted}, TxPkts=${diag.micChunksSent})")
            appendLine("Audio VAD   : Starts=${diag.vadSpeechStarts} Ends=${diag.vadSpeechEnds} BargeIn=${diag.vadBargeIns} Floor=${String.format(Locale.US, "%.4f", diag.noiseFloorRms)}")
            appendLine("Audio Out   : ${diag.outputSampleRateHz}Hz Q=${diag.queueDepth} Drop=${diag.queueOverflows} SpeakerMuted=${diag.isSpeakerMuted}")
            appendLine("Music State : ${phoneAgentExecutor.musicStatusSummary()}")
            appendLine("Permissions : Mic=${hasMicPermission()} | Acc=${YueAccessibilityService.reconcileState(this@MainActivity, prefs)} | BatteryExempt=$batteryExempt | Notif=${YueNotificationListener.isEnabled(this@MainActivity)} | ScreenShare=${ScreenCaptureManager.sessionState(prefs)}")
            appendLine("Acc Logs    : ${YueAccessibilityService.getDiagSummary()}")
            appendLine("Backend/App : $latestBackendStatusText | Gmail=${if (prefs.gmailAccessToken.isNotBlank()) "Authorized" else "Not linked"} | Webhooks=${connectedAppsRepository.getAll().size}")
            appendLine("--- Verified Command History ---")
            val cmds = YueRuntime.commandHistoryStore.getRecent(5)
            if (cmds.isEmpty()) {
                appendLine("No commands executed yet")
            } else {
                cmds.forEach { c ->
                    appendLine("[${c.status}] ${c.intent} (${c.verificationStatus}) -> ${c.result.take(90)}")
                }
            }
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
                    showToast(res.getOrDefault("VRM imported"))
                    refreshStudioScreen()
                    renderGalleryScreen()
                } else {
                    showToast("Invalid VRM: ${res.exceptionOrNull()?.message}")
                }
            }
        } catch (e: Exception) {
            showToast("VRM import error: ${e.message}")
        }
    }

    private fun checkOptionalBackendHealth() {
        uiScope.launch {
            latestBackendStatusText = ExternalBackendClient.checkHealth(prefs).label
            if (activeScreen == ScreenId.SETTINGS) refreshSettingsScreen()
        }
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
                    refreshProfileScreen()
                    showToast("Folder linked: $label ($status)")
                }
            }
        } catch (e: Exception) {
            showToast("Folder error: ${e.message}")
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
            refreshProfileScreen()
            showToast(if (ok) "Linked Firebase: ${parsed.projectId}" else "Firebase init failed")
        } catch (e: Exception) {
            showToast("Firebase error: ${e.message}")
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
                    runOnUiThread { refreshProfileScreen() }
                }
                showToast("Signed in as ${user?.email}")
            } else {
                showToast("Sign-In: ${res.exceptionOrNull()?.message}")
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
                        memoryRepository.syncWithCloudAndFolder { runOnUiThread { refreshProfileScreen() } }
                        showToast("Signed in!")
                    } else {
                        showToast("Login failed: ${r.exceptionOrNull()?.message}")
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
                        memoryRepository.syncWithCloudAndFolder { runOnUiThread { refreshProfileScreen() } }
                        showToast("Account created!")
                    } else {
                        showToast("Sign up failed: ${r.exceptionOrNull()?.message}")
                    }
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
                is GmailAuthOutcome.Authorized -> showToast("Gmail Inbox authorized!")
                is GmailAuthOutcome.NeedsConsent -> gmailAuthLauncher.launch(IntentSenderRequest.Builder(res.pendingIntent.intentSender).build())
                is GmailAuthOutcome.Failed -> showToast("Gmail OAuth: ${res.message}")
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
                showToast("Webhook added")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageConnectorsDialog() {
        val items = connectedAppsRepository.getAll()
        if (items.isEmpty()) {
            showToast("No custom webhooks connected yet")
            return
        }
        val labels = items.map { "${it.name} (${it.method}) — ${it.url}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Connected Apps (Tap to Remove)")
            .setItems(labels) { _, which ->
                connectedAppsRepository.removeByName(items[which].name)
                showToast("Removed ${items[which].name}")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun toggleVisibility(view: View) {
        view.visibility = if (view.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun hasMicPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun nowTime(): String {
        return SimpleDateFormat("h:mm a", Locale.US).format(Date())
    }

    private val hideToastRunnable = Runnable {
        binding.toastPill.visibility = View.GONE
    }

    private fun showToast(msg: String) {
        if (msg.isBlank()) return
        binding.toastPill.text = msg
        binding.toastPill.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideToastRunnable)
        mainHandler.postDelayed(hideToastRunnable, 2400L)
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
        binding.incHome.jarvisOrbView.setPaused(true)
        yueOrbController.setVisibleAndPaused(false, paused = true)
        binding.incHome.yueWaveformView.setPaused(true)
        binding.incLiveModel.liveWaveformView.setPaused(true)
        vrmAvatarController.setPaused(true)
        mainHandler.removeCallbacks(monitorRefreshRunnable)
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused.set(false)
        val orbVisible = activeScreen == ScreenId.HOME && !prefs.homeVrmMode
        binding.incHome.jarvisOrbView.setPaused(!orbVisible || !useNativeOrbFallback)
        yueOrbController.setVisibleAndPaused(orbVisible, paused = false)
        binding.incHome.yueWaveformView.setPaused(false)
        binding.incLiveModel.liveWaveformView.setPaused(false)
        vrmAvatarController.setPaused(false)
        vrmAvatarController.pushSystemPressure()
        refreshSettingsScreen()
        // Reconcile delayed Android Accessibility / MediaProjection service re-binding cleanly
        mainHandler.postDelayed({ if (!isDestroyed) refreshSettingsScreen() }, 350L)
        if (activeScreen == ScreenId.MONITOR) {
            refreshMonitorScreen()
            mainHandler.postDelayed(monitorRefreshRunnable, 1000L)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            while (chatMessages.size > 40) {
                chatMessages.removeAt(0)
            }
            vrmAvatarController.pushSystemPressure()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(YueRuntime.EXTRA_WAKE_TRIGGERED, false)) {
            showToast(YueRuntime.buildWakeGreetingText())
        }
    }

    override fun onDestroy() {
        YueAccessibilityService.onAutomationStateChanged = null
        YueAccessibilityService.onConnectionChanged = null
        ScreenCaptureManager.onSessionStateChanged = null
        YueRuntime.removeUiListener(this)
        YueRuntime.uiConfirmationHandler = null
        YueRuntime.onWakeStateChanged = null
        YueRuntime.onToolExecuted = null
        YueRuntime.commandEngine.onCommandUpdated = null
        mainHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        if (!prefs.heyYueEnabled && !YueAgentForegroundService.isAssistantForegroundActive) {
            voiceSessionManager.endLiveSession()
        }
        yueOrbController.dispose()
        vrmAvatarController.dispose()
        super.onDestroy()
    }
}
