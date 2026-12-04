package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.webkit.WebViewAssetLoader
import com.google.android.material.switchmaterial.SwitchMaterial
import com.uacompanion.riko.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), GeminiLiveClient.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var memoryRepository: MemoryRepository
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

    private val customVrmFile: File by lazy { File(filesDir, "custom_avatar.vrm") }
    private val pendingVrmFile: File by lazy { File(filesDir, "pending_avatar.vrm") }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val isActivityPaused = AtomicBoolean(false)
    private val mouthDispatchPending = AtomicBoolean(false)

    @Volatile
    private var pendingMouthLevel: Float = 0f

    // Live rendering telemetry
    @Volatile
    private var liveFps: Int = 0

    @Volatile
    private var avgFps: Int = 0

    @Volatile
    private var onePercentLowFps: Int = 0

    @Volatile
    private var avgFrameMs: Float = 0f

    @Volatile
    private var avgWorkMs: Float = 0f

    @Volatile
    private var animUpdateMs: Float = 0f

    @Volatile
    private var renderCallMs: Float = 0f

    @Volatile
    private var drawCalls: Int = 0

    @Volatile
    private var triangleCount: Int = 0

    @Volatile
    private var gpuGeometries: Int = 0

    @Volatile
    private var gpuTextures: Int = 0

    @Volatile
    private var activeAdaptiveTier: String = "MEDIUM"

    @Volatile
    private var adaptationReason: String = "Steady"

    @Volatile
    private var currentResScale: Float = VrmQuality.AUTOMATIC.resolutionScale

    @Volatile
    private var modelLoadingStatus: String = "Loading…"

    @Volatile
    private var maxWebGlTextureSize: Int = 2048

    @Volatile
    private var gpuRendererName: String = "Android WebGL"

    @Volatile
    private var isBenchmarkRunning: Boolean = false

    private var settingsRefreshHook: (() -> Unit)? = null

    private val pressureMonitorRunnable = object : Runnable {
        override fun run() {
            if (!isActivityPaused.get()) {
                pushSystemPressureToViewer()
                mainHandler.postDelayed(this, 3000L)
            }
        }
    }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleOrConnectMic()
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission is needed to talk to Yue",
                    Toast.LENGTH_LONG
                ).show()
            }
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

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        installCrashRecorder()
        FirebaseBackend.ensureInitialized(this, prefs)

        memoryRepository = MemoryRepository(this, prefs)
        if (FirebaseBackend.currentUser(this, prefs) != null) {
            memoryRepository.syncWithCloudAndFolder {
                runOnUiThread { settingsRefreshHook?.invoke() }
            }
        }

        currentResScale = prefs.vrmQuality.resolutionScale
        liveClient = GeminiLiveClient(this)
        audioEngine = AudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level -> dispatchMouthLevelCoalesced(level) },
            onSpeakingChanged = { speaking ->
                mainHandler.post {
                    isSpeaking = speaking
                    if (!isActivityPaused.get()) {
                        binding.webView.evaluateJavascript(
                            "window.yueViewer && window.yueViewer.setSpeaking($speaking);",
                            null
                        )
                    }
                    refreshStatusUi()
                }
            }
        )

        setupWebView()
        setupControls()
        refreshHudMeta()

        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
        } else if (!memoryRepository.isMemoryConfigured() && !prefs.memorySetupDismissed) {
            mainHandler.postDelayed({ showMemorySetupDialog() }, 600L)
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

    private fun dispatchMouthLevelCoalesced(level: Float) {
        pendingMouthLevel = level
        if (isActivityPaused.get()) return
        if (mouthDispatchPending.compareAndSet(false, true)) {
            mainHandler.post {
                mouthDispatchPending.set(false)
                if (!isActivityPaused.get()) {
                    val formatted = String.format(Locale.US, "%.4f", pendingMouthLevel)
                    binding.webView.evaluateJavascript(
                        "window.yueViewer && window.yueViewer.setMouthLevel($formatted);",
                        null
                    )
                }
            }
        }
    }

    private fun pushSystemPressureToViewer() {
        val cap = DeviceCapability.inspect(this, maxWebGlTextureSize, gpuRendererName)
        binding.webView.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setSystemPressure(${cap.thermalSeverity}, ${cap.isLowMemory});",
            null
        )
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
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this, "Yue memory folder: $label ($status)", Toast.LENGTH_LONG).show()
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
            appendLine("Set up where Yue stores your name, how you work, and long-term memories:")
            appendLine()
            appendLine("1. Google / Firebase Account — syncs Brain & account storage to Firestore.")
            appendLine("2. Local Memory Folder (like AntiGem) — writes readable yue_memory.md & yue_conversations.md files to a folder you choose.")
            appendLine()
            append("Current: Firebase ${if (firebaseReady) "Linked" else "Not linked"} • $folderMsg")
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("Setup Yue's Brain & Memory")
            .setMessage(msg)
            .setPositiveButton("Select Memory Folder") { _, _ ->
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
        builder.show()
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
                    runOnUiThread { settingsRefreshHook?.invoke() }
                }
                Toast.makeText(this@MainActivity, "Signed in as $label", Toast.LENGTH_LONG).show()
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
        val etName = EditText(this).apply {
            hint = "Your Name (for Sign Up)"
        }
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
                            runOnUiThread { settingsRefreshHook?.invoke() }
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
                            runOnUiThread { settingsRefreshHook?.invoke() }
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
            hint = "e.g. My name is Rohan / I build Android VRM apps"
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
                    settingsRefreshHook?.invoke()
                    Toast.makeText(this, "Saved to Yue brain!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/custom/") { path ->
                val targetFile = when (path) {
                    "avatar.vrm" -> customVrmFile
                    "pending_avatar.vrm" -> pendingVrmFile
                    else -> null
                }
                if (targetFile != null && targetFile.exists()) {
                    try {
                        WebResourceResponse(
                            "application/octet-stream",
                            null,
                            FileInputStream(targetFile)
                        )
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
            }
            .build()

        binding.webView.apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_dark))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.mediaPlaybackRequiresUserGesture = false

            addJavascriptInterface(object {
                @JavascriptInterface
                fun onAvatarReady(displayName: String, url: String) {
                    runOnUiThread {
                        if (url.contains("pending_avatar.vrm") && pendingVrmFile.exists()) {
                            try {
                                pendingVrmFile.copyTo(customVrmFile, overwrite = true)
                                pendingVrmFile.delete()
                                prefs.useCustomVrm = true
                                prefs.customVrmName = displayName
                            } catch (e: Exception) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "Could not persist custom VRM: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        modelLoadingStatus = "Ready"
                        refreshHudMeta()
                        settingsRefreshHook?.invoke()
                    }
                }

                @JavascriptInterface
                fun onAvatarError(msg: String) {
                    runOnUiThread {
                        if (pendingVrmFile.exists()) {
                            pendingVrmFile.delete()
                        }
                        modelLoadingStatus = "Error: $msg"
                        refreshHudMeta()
                        settingsRefreshHook?.invoke()
                        Toast.makeText(this@MainActivity, "Avatar error: $msg", Toast.LENGTH_LONG)
                            .show()
                    }
                }

                @JavascriptInterface
                fun onAvatarStatus(status: String) {
                    runOnUiThread {
                        modelLoadingStatus = status
                        refreshHudMeta()
                        settingsRefreshHook?.invoke()
                    }
                }

                @JavascriptInterface
                fun onRendererTelemetry(rawJson: String) {
                    runOnUiThread {
                        try {
                            val obj = JSONObject(rawJson)
                            liveFps = obj.optInt("liveFps", liveFps)
                            avgFps = obj.optInt("avgFps", avgFps)
                            onePercentLowFps = obj.optInt("onePercentLowFps", onePercentLowFps)
                            avgFrameMs = obj.optDouble("avgFrameMs", 0.0).toFloat()
                            avgWorkMs = obj.optDouble("avgWorkMs", 0.0).toFloat()
                            animUpdateMs = obj.optDouble("animMs", 0.0).toFloat()
                            renderCallMs = obj.optDouble("renderMs", 0.0).toFloat()
                            currentResScale = obj.optDouble("pixelRatio", currentResScale.toDouble()).toFloat()
                            drawCalls = obj.optInt("drawCalls", drawCalls)
                            triangleCount = obj.optInt("triangles", triangleCount)
                            gpuGeometries = obj.optInt("geometries", gpuGeometries)
                            gpuTextures = obj.optInt("textures", gpuTextures)
                            activeAdaptiveTier = obj.optString("activeTier", activeAdaptiveTier)
                            adaptationReason = obj.optString("reason", adaptationReason)
                            refreshHudMeta()
                            settingsRefreshHook?.invoke()
                        } catch (_: Exception) {
                        }
                    }
                }

                @JavascriptInterface
                fun onBenchmarkComplete(rawJson: String) {
                    runOnUiThread {
                        isBenchmarkRunning = false
                        try {
                            val obj = JSONObject(rawJson)
                            val summary = buildString {
                                append("Mode=${obj.optString("mode")}")
                                append(" (${obj.optString("startTier")}->${obj.optString("endTier")}) | ")
                                append("Avg=${obj.optInt("avgFps")} FPS, 1%Low=${obj.optInt("onePercentLowFps")} FPS | ")
                                append("Frame=${obj.optDouble("avgFrameMs")}ms (Work=${obj.optDouble("avgWorkMs")}ms) | ")
                                append("Draws=${obj.optInt("drawCalls")}, Tris=${obj.optInt("triangles")}, DPR=${obj.optDouble("pixelRatio")}x")
                            }
                            if (prefs.baselineBenchmark.isBlank()) {
                                prefs.baselineBenchmark = summary
                            }
                            prefs.latestBenchmark = summary
                            settingsRefreshHook?.invoke()
                            Toast.makeText(
                                this@MainActivity,
                                "Benchmark: Avg ${obj.optInt("avgFps")} FPS (1% low ${obj.optInt("onePercentLowFps")})",
                                Toast.LENGTH_LONG
                            ).show()
                        } catch (_: Exception) {
                            settingsRefreshHook?.invoke()
                        }
                    }
                }

                @JavascriptInterface
                fun onWebGlCapabilities(maxTexSize: Int, gpuRenderer: String) {
                    runOnUiThread {
                        maxWebGlTextureSize = maxTexSize
                        gpuRendererName = gpuRenderer
                        settingsRefreshHook?.invoke()
                    }
                }

                @JavascriptInterface
                fun onCrashReport(source: String, msg: String) {
                    prefs.recordCrashReport(source, msg)
                    runOnUiThread {
                        settingsRefreshHook?.invoke()
                    }
                }
            }, "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }

                @SuppressLint("NewApi")
                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.didCrash() == true
                    } else {
                        true
                    }
                    prefs.recordCrashReport("WebViewRenderer", "RenderProcessGone (didCrash=$crashed)")
                    modelLoadingStatus = "Renderer Crashed"
                    runOnUiThread {
                        refreshHudMeta()
                        settingsRefreshHook?.invoke()
                        Toast.makeText(
                            this@MainActivity,
                            "WebView 3D renderer terminated (low RAM or GPU crash)",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return true
                }
            }

            val cap = DeviceCapability.inspect(this@MainActivity)
            val enableAa = if (cap.tier == CapabilityTier.HIGH && !cap.isLowMemory && cap.availableRamMb >= 1800L) "1" else "0"
            val qualityParam = Uri.encode(prefs.vrmQuality.name)
            val useSavedCustom = prefs.useCustomVrm && customVrmFile.exists()
            val avatarUrl = if (useSavedCustom) {
                "https://appassets.androidplatform.net/custom/avatar.vrm"
            } else {
                if (prefs.useCustomVrm && !customVrmFile.exists()) {
                    prefs.resetAvatarToDefault()
                }
                "./sample_avatar.vrm"
            }
            val avatarName = if (useSavedCustom) prefs.customVrmName else Prefs.DEFAULT_AVATAR_LABEL

            loadUrl(
                "https://appassets.androidplatform.net/assets/web/index.html" +
                    "?quality=$qualityParam" +
                    "&avatar=${Uri.encode(avatarUrl)}" +
                    "&avatarName=${Uri.encode(avatarName)}" +
                    "&deviceTier=${Uri.encode(cap.tier.name)}" +
                    "&lowMem=${if (cap.isLowMemory) "1" else "0"}" +
                    "&thermal=${cap.thermalSeverity}" +
                    "&aa=$enableAa"
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnSettings.setOnClickListener { showSettingsDialog(firstRun = false) }

        binding.btnResetCamera.setOnClickListener {
            binding.webView.evaluateJavascript(
                "window.yueViewer && window.yueViewer.resetCamera();",
                null
            )
        }

        binding.btnLoadVrm.setOnClickListener {
            vrmPickerLauncher.launch(arrayOf("*/*"))
        }

        binding.btnLoadVrm.setOnLongClickListener {
            resetAvatarToDefault()
            true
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
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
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
        }
        if (!liveClient.isReady) {
            connectLiveIfReady(startMic = false)
            binding.root.postDelayed({ liveClient.sendTextMessage(text) }, 900L)
        } else {
            liveClient.sendTextMessage(text)
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "custom_avatar.vrm"
    }

    private fun isValidGlbHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 12L) return false
        return try {
            FileInputStream(file).use { fis ->
                val header = ByteArray(4)
                if (fis.read(header) != 4) return false
                header[0] == 'g'.code.toByte() &&
                    header[1] == 'l'.code.toByte() &&
                    header[2] == 'T'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun importCustomVrm(uri: Uri) {
        val displayName = resolveDisplayName(uri)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                pendingVrmFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            } ?: throw IllegalStateException("Unable to open selected file")

            if (!isValidGlbHeader(pendingVrmFile)) {
                pendingVrmFile.delete()
                modelLoadingStatus = "Error: Not a valid GLB/VRM file"
                refreshHudMeta()
                settingsRefreshHook?.invoke()
                Toast.makeText(
                    this,
                    "Invalid VRM file (missing glTF/GLB binary header)",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            modelLoadingStatus = "Validating & loading $displayName…"
            refreshHudMeta()
            settingsRefreshHook?.invoke()

            val url =
                "https://appassets.androidplatform.net/custom/pending_avatar.vrm?t=${System.currentTimeMillis()}"
            val safeNameJs = JSONObject.quote(displayName)
            val safeUrlJs = JSONObject.quote(url)
            binding.webView.evaluateJavascript(
                "window.yueViewer && window.yueViewer.loadAvatar($safeUrlJs, $safeNameJs);",
                null
            )
        } catch (e: Exception) {
            pendingVrmFile.delete()
            modelLoadingStatus = "Error: ${e.message}"
            refreshHudMeta()
            settingsRefreshHook?.invoke()
            Toast.makeText(this, "Failed to import VRM: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun resetAvatarToDefault() {
        if (pendingVrmFile.exists()) pendingVrmFile.delete()
        if (customVrmFile.exists()) customVrmFile.delete()
        prefs.resetAvatarToDefault()
        modelLoadingStatus = "Loading default Yue model…"
        refreshHudMeta()
        settingsRefreshHook?.invoke()

        val safeNameJs = JSONObject.quote(Prefs.DEFAULT_AVATAR_LABEL)
        binding.webView.evaluateJavascript(
            "window.yueViewer && window.yueViewer.loadAvatar('./sample_avatar.vrm', $safeNameJs);",
            null
        )
        Toast.makeText(this, "Restored default Yue VRM model", Toast.LENGTH_SHORT).show()
    }

    private fun applyQualitySelection(quality: VrmQuality) {
        prefs.vrmQuality = quality
        currentResScale = quality.resolutionScale
        val safeQualityJs = JSONObject.quote(quality.name)
        binding.webView.evaluateJavascript(
            "window.yueViewer && window.yueViewer.applyQuality($safeQualityJs);",
            null
        )
        refreshHudMeta()
        settingsRefreshHook?.invoke()
    }

    private fun showSettingsDialog(firstRun: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)

        // Section 0: Google Account, Firebase & Yue Brain
        val tvAccountStatus = view.findViewById<TextView>(R.id.tvAccountStatus)
        val tvFirebaseStatus = view.findViewById<TextView>(R.id.tvFirebaseStatus)
        val tvMemoryFolderStatus = view.findViewById<TextView>(R.id.tvMemoryFolderStatus)
        val tvMemoryStats = view.findViewById<TextView>(R.id.tvMemoryStats)
        val btnGoogleSignIn = view.findViewById<Button>(R.id.btnGoogleSignIn)
        val btnEmailAuth = view.findViewById<Button>(R.id.btnEmailAuth)
        val btnImportGoogleServices = view.findViewById<Button>(R.id.btnImportGoogleServices)
        val btnSelectMemoryFolder = view.findViewById<Button>(R.id.btnSelectMemoryFolder)
        val btnViewMemories = view.findViewById<Button>(R.id.btnViewMemories)
        val btnSyncMemoryNow = view.findViewById<Button>(R.id.btnSyncMemoryNow)
        val btnBackupVrmCloud = view.findViewById<Button>(R.id.btnBackupVrmCloud)
        val btnSignOut = view.findViewById<Button>(R.id.btnSignOut)
        val tvSigningSha1 = view.findViewById<TextView>(R.id.tvSigningSha1)

        // Section 1: AI & Gemini
        val etApiKey = view.findViewById<EditText>(R.id.etApiKey)
        val spModel = view.findViewById<Spinner>(R.id.spModel)
        val etPrompt = view.findViewById<EditText>(R.id.etSystemPrompt)
        val btnResetPrompt = view.findViewById<Button>(R.id.btnResetPrompt)

        // Section 2: Voice & Audio
        val spVoice = view.findViewById<Spinner>(R.id.spVoice)
        val swPushToTalk = view.findViewById<SwitchMaterial>(R.id.swPushToTalk)
        val tvAudioPipelineStatus = view.findViewById<TextView>(R.id.tvAudioPipelineStatus)

        // Section 3: Avatar Model
        val tvActiveModelName = view.findViewById<TextView>(R.id.tvActiveModelName)
        val tvModelLoadingStatus = view.findViewById<TextView>(R.id.tvModelLoadingStatus)
        val btnImportVrmSettings = view.findViewById<Button>(R.id.btnImportVrmSettings)
        val btnResetDefaultVrm = view.findViewById<Button>(R.id.btnResetDefaultVrm)

        // Section 4: Adaptive Avatar Quality
        val cardAuto = view.findViewById<LinearLayout>(R.id.cardQualityAuto)
        val cardHigh = view.findViewById<LinearLayout>(R.id.cardQualityHigh)
        val cardMedium = view.findViewById<LinearLayout>(R.id.cardQualityMedium)
        val cardLow = view.findViewById<LinearLayout>(R.id.cardQualityLow)
        val tvQualitySummary = view.findViewById<TextView>(R.id.tvQualitySummary)
        val btnApplyQuality = view.findViewById<Button>(R.id.btnApplyQuality)

        // Section 5: Performance & Benchmark
        val tvPerfInfo = view.findViewById<TextView>(R.id.tvPerfInfo)
        val btnRunBenchmark = view.findViewById<Button>(R.id.btnRunBenchmark)
        val btnTrimMemory = view.findViewById<Button>(R.id.btnTrimMemory)
        val tvBenchmarkResult = view.findViewById<TextView>(R.id.tvBenchmarkResult)

        // Section 6: Diagnostic Dashboard & Crash Log
        val tvDiagnostics = view.findViewById<TextView>(R.id.tvDiagnostics)
        val btnRefreshDiagnostics = view.findViewById<Button>(R.id.btnRefreshDiagnostics)
        val btnClearCrashes = view.findViewById<Button>(R.id.btnClearCrashes)

        etApiKey.setText(prefs.apiKey)
        etPrompt.setText(prefs.systemPrompt)
        swPushToTalk.isChecked = prefs.pushToTalk

        spModel.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            Prefs.SUPPORTED_MODELS
        )
        spModel.setSelection(Prefs.SUPPORTED_MODELS.indexOf(prefs.model).coerceAtLeast(0))

        spVoice.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            Prefs.SUPPORTED_VOICES
        )
        spVoice.setSelection(Prefs.SUPPORTED_VOICES.indexOf(prefs.voice).coerceAtLeast(0))

        var selectedQuality = prefs.vrmQuality
        val signingSha1 = FirebaseBackend.getAppSigningSha1(this)

        fun renderQualityCards() {
            cardAuto.setBackgroundResource(
                if (selectedQuality == VrmQuality.AUTOMATIC) R.drawable.bg_quality_card_selected
                else R.drawable.bg_quality_card
            )
            cardHigh.setBackgroundResource(
                if (selectedQuality == VrmQuality.HIGH) R.drawable.bg_quality_card_selected
                else R.drawable.bg_quality_card
            )
            cardMedium.setBackgroundResource(
                if (selectedQuality == VrmQuality.MEDIUM) R.drawable.bg_quality_card_selected
                else R.drawable.bg_quality_card
            )
            cardLow.setBackgroundResource(
                if (selectedQuality == VrmQuality.LOW) R.drawable.bg_quality_card_selected
                else R.drawable.bg_quality_card
            )
        }

        fun refreshAllSettingsReadouts() {
            val user = FirebaseBackend.currentUser(this, prefs)
            val fbLinked = FirebaseBackend.isConfigured(this, prefs)
            val folderOk = memoryRepository.isLocalFolderConfigured()

            tvAccountStatus.text = if (user != null) {
                "Account: ${user.displayName ?: "Signed In"} (${user.email ?: user.uid.take(8)})"
            } else {
                "Account: Not signed in (Offline / Local mode)"
            }
            tvFirebaseStatus.text = if (fbLinked) {
                "Firebase Backend: Connected • Auth + Firestore + Storage ready"
            } else {
                "Firebase Backend: Not linked (Tap Link google-services.json)"
            }
            tvMemoryFolderStatus.text = if (folderOk) {
                "Local Folder (AntiGem style): ${prefs.localMemoryFolderLabel} (yue_memory.md)"
            } else {
                "Local Folder: Not selected"
            }
            tvMemoryStats.text =
                "Brain Memories: ${memoryRepository.count()} saved • ${prefs.lastCloudSyncStatus}"
            tvSigningSha1.text = "APK Signing SHA-1: $signingSha1"
            btnSignOut.visibility = if (user != null) View.VISIBLE else View.GONE

            val cap = DeviceCapability.inspect(this, maxWebGlTextureSize, gpuRendererName)
            val diag = audioEngine.getDiagnostics()
            val activeModelLabel =
                if (prefs.useCustomVrm && customVrmFile.exists()) prefs.customVrmName
                else Prefs.DEFAULT_AVATAR_LABEL

            tvActiveModelName.text = "Current Model: $activeModelLabel"
            tvModelLoadingStatus.text = "Loading Status: $modelLoadingStatus"

            tvAudioPipelineStatus.text =
                "Mic: ${if (diag.isRecording) "Active" else "Idle"} (${diag.inputSampleRateHz} Hz PCM) • " +
                    "Playback: ${if (diag.isPlaying) "Speaking" else "Idle"} (${diag.outputSampleRateHz} Hz PCM)"

            tvQualitySummary.text = buildString {
                appendLine("Mode Selected  : ${selectedQuality.title} (Active Mode: ${prefs.vrmQuality.title})")
                appendLine("Adaptive Tier  : $activeAdaptiveTier ($adaptationReason)")
                appendLine("Device Tier    : ${cap.tier.label} (Class ${cap.memoryClassMb} MB)")
                append("FPS Telemetry  : Live ${liveFps} | Avg ${avgFps} | 1%Low ${onePercentLowFps}")
            }

            tvPerfInfo.text = buildString {
                appendLine("FPS (Live/Avg/1%Low): $liveFps / $avgFps / $onePercentLowFps fps")
                appendLine("Frame Time (Interval/Work): ${String.format(Locale.US, "%.1f", avgFrameMs)}ms / ${String.format(Locale.US, "%.1f", avgWorkMs)}ms")
                appendLine("Anim / Render Pass : ${String.format(Locale.US, "%.2f", animUpdateMs)}ms / ${String.format(Locale.US, "%.2f", renderCallMs)}ms")
                appendLine("Render Pixel Ratio : ${String.format(Locale.US, "%.2fx", currentResScale)} ($activeAdaptiveTier)")
                appendLine("Draw Calls / Tris  : $drawCalls draws / $triangleCount tris (Geos:$gpuGeometries Tex:$gpuTextures)")
                appendLine("System / App RAM   : Avail ${cap.availableRamMb}/${cap.totalRamMb} MB • App Heap ${cap.appRamMb} MB")
                appendLine("Thermal Status     : ${cap.thermalLabel} (Level ${cap.thermalSeverity})")
                append("GPU / Max Texture  : ${cap.gpuRenderer} (${cap.maxWebGlTextureSize}px)")
            }

            btnRunBenchmark.isEnabled = !isBenchmarkRunning
            btnRunBenchmark.text = if (isBenchmarkRunning) "Running 8s Test…" else "Run Benchmark (8s)"

            val latestBench = prefs.latestBenchmark.ifBlank { "Tap Run Benchmark (8s) for live device measurement." }
            val priorBench = prefs.baselineBenchmark.ifBlank { "None yet" }
            tvBenchmarkResult.text = buildString {
                appendLine("Pre-Opt Reported   : LOW 12-15fps | MED 6-8fps | HIGH 0-1fps crash")
                appendLine("First Saved Run    : $priorBench")
                append("Latest Benchmark   : $latestBench")
            }

            val geminiState = when {
                liveClient.isReady -> "Connected"
                isConnecting -> "Connecting"
                else -> "Disconnected"
            }

            tvDiagnostics.text = buildString {
                appendLine("Gemini Live     : $geminiState (Network off render thread)")
                appendLine("Microphone      : ${if (diag.isRecording) "Recording" else "Idle"} (${diag.inputSampleRateHz}Hz PCM)")
                appendLine("Audio Playback  : ${if (diag.isPlaying) "Playing" else "Idle"} (${diag.outputSampleRateHz}Hz PCM)")
                appendLine("Active VRM      : $activeModelLabel ($modelLoadingStatus)")
                appendLine("Chunks / Queued : ${diag.chunksReceived} rx (${diag.bytesReceived} B) | Q=${diag.queueDepth} (${diag.queuedBytes} B)")
                appendLine("Overflows/Write : Overflows=${diag.queueOverflows} | Written=${diag.bytesWritten} B (Partial=${diag.partialWrites})")
                appendLine("Interrupt/Turns : Interrupts=${diag.playbackInterruptions} | Turns=${diag.turnCompletions} | TrackErr=${diag.audioTrackErrors}")
                append("Crash/GL Logs   :\n${prefs.getCrashReports()}")
            }
        }

        btnGoogleSignIn.setOnClickListener { launchGoogleSignInFlow() }
        btnEmailAuth.setOnClickListener { showEmailAuthDialog() }
        btnImportGoogleServices.setOnClickListener {
            googleServicesPickerLauncher.launch(arrayOf("application/json", "*/*"))
        }
        btnSelectMemoryFolder.setOnClickListener { folderPickerLauncher.launch(null) }
        btnViewMemories.setOnClickListener { showMemoryBrainDialog() }
        btnSyncMemoryNow.setOnClickListener {
            memoryRepository.syncWithCloudAndFolder { status ->
                runOnUiThread {
                    refreshAllSettingsReadouts()
                    Toast.makeText(this, "Synced: $status", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnBackupVrmCloud.setOnClickListener {
            if (!customVrmFile.exists()) {
                Toast.makeText(this, "Import a custom .vrm first to back it up", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            uiScope.launch {
                val res = FirebaseBackend.backupFileToStorage(
                    this@MainActivity,
                    prefs,
                    customVrmFile,
                    prefs.customVrmName.ifBlank { "custom_avatar.vrm" }
                )
                if (res.isSuccess) {
                    Toast.makeText(this@MainActivity, "Backed up VRM to Firebase Storage!", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@MainActivity, "Backup failed: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
        btnSignOut.setOnClickListener {
            FirebaseBackend.signOut(this, prefs)
            refreshAllSettingsReadouts()
            Toast.makeText(this, "Signed out", Toast.LENGTH_SHORT).show()
        }

        fun selectQualityWithWarning(target: VrmQuality) {
            if (target == VrmQuality.HIGH) {
                val cap = DeviceCapability.inspect(this, maxWebGlTextureSize, gpuRendererName)
                if (DeviceCapability.shouldWarnForHigh(cap)) {
                    AlertDialog.Builder(this)
                        .setTitle("High Quality Adaptive Notice")
                        .setMessage(
                            "Your device currently reports ${cap.availableRamMb} MB available RAM " +
                                "(${cap.tier.label}). Yue's AdaptiveQualityController will cap heavy shaders/textures automatically to prevent crashes, or you can use AUTOMATIC / MEDIUM."
                        )
                        .setPositiveButton("Use AUTOMATIC (Safe)") { _, _ ->
                            selectedQuality = VrmQuality.AUTOMATIC
                            renderQualityCards()
                            refreshAllSettingsReadouts()
                        }
                        .setNegativeButton("Prefer HIGH") { _, _ ->
                            selectedQuality = VrmQuality.HIGH
                            renderQualityCards()
                            refreshAllSettingsReadouts()
                        }
                        .show()
                    return
                }
            }
            selectedQuality = target
            renderQualityCards()
            refreshAllSettingsReadouts()
        }

        cardAuto.setOnClickListener { selectQualityWithWarning(VrmQuality.AUTOMATIC) }
        cardHigh.setOnClickListener { selectQualityWithWarning(VrmQuality.HIGH) }
        cardMedium.setOnClickListener { selectQualityWithWarning(VrmQuality.MEDIUM) }
        cardLow.setOnClickListener { selectQualityWithWarning(VrmQuality.LOW) }

        btnApplyQuality.setOnClickListener {
            applyQualitySelection(selectedQuality)
            refreshAllSettingsReadouts()
            Toast.makeText(
                this,
                "Applied ${selectedQuality.title} mode",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnRunBenchmark.setOnClickListener {
            if (!isBenchmarkRunning) {
                isBenchmarkRunning = true
                refreshAllSettingsReadouts()
                binding.webView.evaluateJavascript(
                    "window.yueViewer && window.yueViewer.startBenchmark();",
                    null
                )
            }
        }

        btnImportVrmSettings.setOnClickListener {
            vrmPickerLauncher.launch(arrayOf("*/*"))
        }

        btnResetDefaultVrm.setOnClickListener {
            resetAvatarToDefault()
            refreshAllSettingsReadouts()
        }

        btnResetPrompt.setOnClickListener {
            prefs.resetSystemPromptToDefault()
            etPrompt.setText(Prefs.DEFAULT_SYSTEM_PROMPT)
            Toast.makeText(this, "Restored default Yue identity prompt", Toast.LENGTH_SHORT).show()
        }

        btnTrimMemory.setOnClickListener {
            transcriptBuffer.clear()
            currentUserTurn.clear()
            currentYueTurn.clear()
            renderTranscript()
            binding.webView.freeMemory()
            System.gc()
            refreshAllSettingsReadouts()
            Toast.makeText(this, "Trimmed memory & transcript cache", Toast.LENGTH_SHORT).show()
        }

        btnClearCrashes.setOnClickListener {
            prefs.clearCrashReports()
            refreshAllSettingsReadouts()
        }

        btnRefreshDiagnostics.setOnClickListener { refreshAllSettingsReadouts() }

        renderQualityCards()
        refreshAllSettingsReadouts()
        settingsRefreshHook = { refreshAllSettingsReadouts() }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (firstRun) "Setup Gemini Live & Brain for Yue" else "Yue • Account, Brain & Performance")
            .setView(view)
            .setPositiveButton("Save & Connect") { _, _ ->
                prefs.apiKey = etApiKey.text.toString()
                prefs.model = spModel.selectedItem.toString()
                prefs.voice = spVoice.selectedItem.toString()
                prefs.systemPrompt = etPrompt.text.toString().ifBlank { Prefs.DEFAULT_SYSTEM_PROMPT }
                prefs.pushToTalk = swPushToTalk.isChecked

                if (selectedQuality != prefs.vrmQuality) {
                    applyQualitySelection(selectedQuality)
                }

                if (prefs.apiKey.isNotBlank()) {
                    connectLiveIfReady(startMic = false)
                }
                if (firstRun && !memoryRepository.isMemoryConfigured() && !prefs.memorySetupDismissed) {
                    mainHandler.postDelayed({ showMemorySetupDialog() }, 300L)
                }
            }
            .setNegativeButton("Close") { _, _ ->
                if (selectedQuality != prefs.vrmQuality) {
                    applyQualitySelection(selectedQuality)
                }
            }
            .create()

        dialog.setOnDismissListener {
            settingsRefreshHook = null
        }
        dialog.show()
    }

    private fun refreshHudMeta() {
        val activeModel =
            if (prefs.useCustomVrm && customVrmFile.exists()) prefs.customVrmName
            else "Yue"
        val fpsPart = if (liveFps > 0) "${liveFps}fps (1%:${onePercentLowFps})" else modelLoadingStatus
        binding.hudMetaText.text = "$activeModel • $activeAdaptiveTier • $fpsPart"
    }

    private fun refreshStatusUi() {
        when {
            !liveClient.isReady -> {
                setStatus(getString(R.string.status_disconnected), R.color.text_secondary)
                binding.btnMic.setImageResource(R.drawable.ic_mic_off)
                binding.btnMic.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_purple))
            }

            isSpeaking -> {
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
                setStatus(getString(R.string.status_ready), R.color.accent_green)
                binding.btnMic.setImageResource(R.drawable.ic_mic)
                binding.btnMic.backgroundTintList =
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green))
            }

            else -> {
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
            "Tap the Mic button to talk with Yue, or type below."
        }
        binding.transcriptScroll.post {
            binding.transcriptScroll.fullScroll(View.FOCUS_DOWN)
        }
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
                        appendLine("[Brain saved (${saved.category}): ${saved.content}]")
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
                    if (removed > 0) appendLine("[Brain removed $removed memory entry(s)]")
                    settingsRefreshHook?.invoke()
                }
                "Removed $removed memory entries"
            }

            else -> "Unknown tool"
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
            setStatus("Error: $message", R.color.accent_red)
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
        mainHandler.removeCallbacks(pressureMonitorRunnable)
        binding.webView.evaluateJavascript("window.yueViewer && window.yueViewer.setPaused(true);", null)
        binding.webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused.set(false)
        binding.webView.onResume()
        binding.webView.evaluateJavascript("window.yueViewer && window.yueViewer.setPaused(false);", null)
        mainHandler.postDelayed(pressureMonitorRunnable, 1500L)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            if (transcriptBuffer.length > 1500) {
                transcriptBuffer.delete(0, transcriptBuffer.length - 1000)
            }
            binding.webView.evaluateJavascript(
                "window.yueViewer && window.yueViewer.setSystemPressure(3, true);",
                null
            )
        }
    }

    override fun onDestroy() {
        settingsRefreshHook = null
        mainHandler.removeCallbacksAndMessages(null)
        uiScope.cancel()
        audioEngine.release()
        liveClient.disconnect()
        binding.webView.destroy()
        super.onDestroy()
    }
}
