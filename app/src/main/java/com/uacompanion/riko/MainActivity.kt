package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.JavascriptInterface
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
import androidx.webkit.WebViewAssetLoader
import com.google.android.material.switchmaterial.SwitchMaterial
import com.uacompanion.riko.databinding.ActivityMainBinding
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class MainActivity : AppCompatActivity(), GeminiLiveClient.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var liveClient: GeminiLiveClient
    private lateinit var audioEngine: AudioEngine

    private var isMicActive = false
    private var isTranscriptVisible = true
    private var isSpeaking = false
    private var isConnecting = false
    private val transcriptBuffer = StringBuilder()
    private val currentUserTurn = StringBuilder()
    private val currentUaTurn = StringBuilder()

    private val customVrmFile: File by lazy { File(filesDir, "custom_avatar.vrm") }
    private val pendingVrmFile: File by lazy { File(filesDir, "pending_avatar.vrm") }

    @Volatile
    private var currentFps: Int = 0

    @Volatile
    private var currentResScale: Float = VrmQuality.MEDIUM.resolutionScale

    @Volatile
    private var modelLoadingStatus: String = "Loading…"

    @Volatile
    private var maxWebGlTextureSize: Int = 2048

    @Volatile
    private var gpuRendererName: String = "Android WebGL"

    // Live Settings dialog view callbacks when open
    private var settingsRefreshHook: (() -> Unit)? = null

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleOrConnectMic()
            } else {
                Toast.makeText(
                    this,
                    "Microphone permission is needed to talk to UA",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    private val vrmPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importCustomVrm(uri)
        }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        currentResScale = prefs.vrmQuality.resolutionScale
        liveClient = GeminiLiveClient(this)
        audioEngine = AudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level ->
                runOnUiThread {
                    val formatted = String.format(Locale.US, "%.4f", level)
                    binding.webView.evaluateJavascript(
                        "window.uaViewer && window.uaViewer.setMouthLevel($formatted);",
                        null
                    )
                }
            },
            onSpeakingChanged = { speaking ->
                runOnUiThread {
                    isSpeaking = speaking
                    binding.webView.evaluateJavascript(
                        "window.uaViewer && window.uaViewer.setSpeaking($speaking);",
                        null
                    )
                    refreshStatusUi()
                }
            }
        )

        setupWebView()
        setupControls()
        refreshHudMeta()

        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
        }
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
                fun onRendererStats(fps: Int, scale: Float, quality: String) {
                    runOnUiThread {
                        currentFps = fps
                        currentResScale = scale
                        refreshHudMeta()
                        settingsRefreshHook?.invoke()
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
            }, "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
            }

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
                    "&avatarName=${Uri.encode(avatarName)}"
            )
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnSettings.setOnClickListener { showSettingsDialog(firstRun = false) }

        binding.btnResetCamera.setOnClickListener {
            binding.webView.evaluateJavascript(
                "window.uaViewer && window.uaViewer.resetCamera();",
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
        liveClient.connect(key, prefs.model, prefs.voice, prefs.systemPrompt)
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
            val safeNameJs = org.json.JSONObject.quote(displayName)
            val safeUrlJs = org.json.JSONObject.quote(url)
            binding.webView.evaluateJavascript(
                "window.uaViewer && window.uaViewer.loadAvatar($safeUrlJs, $safeNameJs);",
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
        modelLoadingStatus = "Loading default UA model…"
        refreshHudMeta()
        settingsRefreshHook?.invoke()

        val safeNameJs = org.json.JSONObject.quote(Prefs.DEFAULT_AVATAR_LABEL)
        binding.webView.evaluateJavascript(
            "window.uaViewer && window.uaViewer.loadAvatar('./sample_avatar.vrm', $safeNameJs);",
            null
        )
        Toast.makeText(this, "Restored default UA VRM model", Toast.LENGTH_SHORT).show()
    }

    private fun applyQualitySelection(quality: VrmQuality) {
        prefs.vrmQuality = quality
        currentResScale = quality.resolutionScale
        val safeQualityJs = org.json.JSONObject.quote(quality.name)
        binding.webView.evaluateJavascript(
            "window.uaViewer && window.uaViewer.applyQuality($safeQualityJs);",
            null
        )
        refreshHudMeta()
        settingsRefreshHook?.invoke()
    }

    private fun showSettingsDialog(firstRun: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)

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

        // Section 4: Avatar Quality
        val cardHigh = view.findViewById<LinearLayout>(R.id.cardQualityHigh)
        val cardMedium = view.findViewById<LinearLayout>(R.id.cardQualityMedium)
        val cardLow = view.findViewById<LinearLayout>(R.id.cardQualityLow)
        val tvQualitySummary = view.findViewById<TextView>(R.id.tvQualitySummary)
        val btnApplyQuality = view.findViewById<Button>(R.id.btnApplyQuality)

        // Section 5: Performance
        val tvPerfInfo = view.findViewById<TextView>(R.id.tvPerfInfo)
        val btnTrimMemory = view.findViewById<Button>(R.id.btnTrimMemory)

        // Section 6: Diagnostics
        val tvDiagnostics = view.findViewById<TextView>(R.id.tvDiagnostics)
        val btnRefreshDiagnostics = view.findViewById<Button>(R.id.btnRefreshDiagnostics)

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

        fun renderQualityCards() {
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
                appendLine("Selected: ${selectedQuality.title} (Active: ${prefs.vrmQuality.title})")
                appendLine("Device RAM Class: ${cap.memoryClassMb} MB (${cap.tier.label})")
                appendLine("Resolution Scale: ${String.format(Locale.US, "%.2fx", currentResScale)}")
                appendLine("Current FPS: ${if (currentFps > 0) "$currentFps fps" else "Measuring…"}")
                append("Model Status: $modelLoadingStatus")
            }

            tvPerfInfo.text = buildString {
                appendLine("Total RAM: ${cap.totalRamMb} MB • Available RAM: ${cap.availableRamMb} MB")
                appendLine("Low Memory Flag: ${cap.isLowMemory} • CPU Cores: ${cap.cpuCores}")
                appendLine("GPU: ${cap.gpuRenderer} • Max Tex: ${cap.maxWebGlTextureSize}px")
                append("Profile Caps: Max ${selectedQuality.maxFps} fps • Shadows: ${selectedQuality.shadowLabel} • Textures: ${selectedQuality.textureLabel}")
            }

            val geminiState = when {
                liveClient.isReady -> "Connected"
                isConnecting -> "Connecting"
                else -> "Disconnected"
            }

            tvDiagnostics.text = buildString {
                appendLine("Gemini Live     : $geminiState")
                appendLine("Microphone      : ${if (diag.isRecording) "Recording" else "Idle"} (${diag.inputSampleRateHz}Hz PCM)")
                appendLine("Audio Playback  : ${if (diag.isPlaying) "Playing" else "Idle"} (${diag.outputSampleRateHz}Hz PCM)")
                appendLine("Active VRM      : $activeModelLabel ($modelLoadingStatus)")
                appendLine("Quality Profile : ${prefs.vrmQuality.title} (${String.format(Locale.US, "%.2fx", currentResScale)}, ${currentFps}fps)")
                appendLine("Chunks Received : ${diag.chunksReceived} (${diag.bytesReceived} B)")
                appendLine("Queue Depth     : ${diag.queueDepth} chunks (${diag.queuedBytes} B)")
                appendLine("Queue Overflows : ${diag.queueOverflows}")
                appendLine("Bytes Written   : ${diag.bytesWritten} B (Partial: ${diag.partialWrites})")
                appendLine("Interruptions   : ${diag.playbackInterruptions} • Turns: ${diag.turnCompletions}")
                append("AudioTrack Errs : ${diag.audioTrackErrors}")
            }
        }

        fun selectQualityWithWarning(target: VrmQuality) {
            if (target == VrmQuality.HIGH) {
                val cap = DeviceCapability.inspect(this, maxWebGlTextureSize, gpuRendererName)
                if (DeviceCapability.shouldWarnForHigh(cap)) {
                    AlertDialog.Builder(this)
                        .setTitle("High Quality Memory Warning")
                        .setMessage(
                            "Your device currently reports ${cap.availableRamMb} MB available RAM " +
                                "(${cap.tier.label}). Running HIGH quality may cause lag or WebGL memory loss.\n\n" +
                                "MEDIUM is safer for smooth voice and VRM animation."
                        )
                        .setPositiveButton("Use MEDIUM (Safer)") { _, _ ->
                            selectedQuality = VrmQuality.MEDIUM
                            renderQualityCards()
                            refreshAllSettingsReadouts()
                        }
                        .setNegativeButton("Keep HIGH Anyway") { _, _ ->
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

        cardHigh.setOnClickListener { selectQualityWithWarning(VrmQuality.HIGH) }
        cardMedium.setOnClickListener { selectQualityWithWarning(VrmQuality.MEDIUM) }
        cardLow.setOnClickListener { selectQualityWithWarning(VrmQuality.LOW) }

        btnApplyQuality.setOnClickListener {
            applyQualitySelection(selectedQuality)
            refreshAllSettingsReadouts()
            Toast.makeText(
                this,
                "Applied ${selectedQuality.title} avatar quality",
                Toast.LENGTH_SHORT
            ).show()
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
            Toast.makeText(this, "Restored default UA identity prompt", Toast.LENGTH_SHORT).show()
        }

        btnTrimMemory.setOnClickListener {
            transcriptBuffer.clear()
            currentUserTurn.clear()
            currentUaTurn.clear()
            renderTranscript()
            System.gc()
            refreshAllSettingsReadouts()
            Toast.makeText(this, "Cleared transcript buffer", Toast.LENGTH_SHORT).show()
        }

        btnRefreshDiagnostics.setOnClickListener { refreshAllSettingsReadouts() }

        renderQualityCards()
        refreshAllSettingsReadouts()
        settingsRefreshHook = { refreshAllSettingsReadouts() }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (firstRun) "Setup Gemini Live for UA" else "Yue • UA Settings")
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
            else "UA Default"
        val fpsPart = if (currentFps > 0) "${currentFps}fps" else modelLoadingStatus
        binding.hudMetaText.text = "$activeModel • ${prefs.vrmQuality.title} • $fpsPart"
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
            if (currentUaTurn.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("UA: ").append(currentUaTurn)
            }
        }
        binding.transcriptText.text = display.ifBlank {
            "Tap the Mic button to talk with UA, or type below."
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
                appendLine("You: ${currentUserTurn.toString().trim()}")
                currentUserTurn.clear()
            }
            currentUaTurn.append(text)
            renderTranscript()
        }
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        runOnUiThread {
            if (currentUaTurn.isNotEmpty()) {
                appendLine("UA: ${currentUaTurn.toString().trim()} [interrupted]")
                currentUaTurn.clear()
            }
            renderTranscript()
            refreshStatusUi()
        }
    }

    override fun onTurnComplete() {
        audioEngine.markTurnComplete()
        runOnUiThread {
            if (currentUserTurn.isNotEmpty()) {
                appendLine("You: ${currentUserTurn.toString().trim()}")
                currentUserTurn.clear()
            }
            if (currentUaTurn.isNotEmpty()) {
                appendLine("UA: ${currentUaTurn.toString().trim()}")
                currentUaTurn.clear()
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
        binding.webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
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
        audioEngine.release()
        liveClient.disconnect()
        binding.webView.destroy()
        super.onDestroy()
    }
}
