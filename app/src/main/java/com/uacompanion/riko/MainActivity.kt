package com.uacompanion.riko

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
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
import android.widget.Spinner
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
    private val transcriptBuffer = StringBuilder()
    private val currentUserTurn = StringBuilder()
    private val currentRikoTurn = StringBuilder()

    private val customVrmFile: File by lazy { File(filesDir, "custom_avatar.vrm") }

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                toggleOrConnectMic()
            } else {
                Toast.makeText(this, "Microphone permission is needed to talk to Riko", Toast.LENGTH_LONG).show()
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
        liveClient = GeminiLiveClient(this)
        audioEngine = AudioEngine(
            onMicChunk = { bytes, len -> liveClient.sendAudioChunk(bytes, len) },
            onMouthLevel = { level ->
                runOnUiThread {
                    val formatted = String.format(Locale.US, "%.4f", level)
                    binding.webView.evaluateJavascript(
                        "window.rikoViewer && window.rikoViewer.setMouthLevel($formatted);",
                        null
                    )
                }
            },
            onSpeakingChanged = { speaking ->
                runOnUiThread {
                    isSpeaking = speaking
                    binding.webView.evaluateJavascript(
                        "window.rikoViewer && window.rikoViewer.setSpeaking($speaking);",
                        null
                    )
                    refreshStatusUi()
                }
            }
        )

        setupWebView()
        setupControls()

        if (prefs.apiKey.isBlank()) {
            showSettingsDialog(firstRun = true)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/custom/") { path ->
                if (path == "avatar.vrm" && customVrmFile.exists()) {
                    try {
                        WebResourceResponse(
                            "application/octet-stream",
                            null,
                            FileInputStream(customVrmFile)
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
                fun onAvatarReady() {
                    runOnUiThread {
                        if (customVrmFile.exists()) {
                            // Ensure user sees default or custom cleanly
                        }
                    }
                }

                @JavascriptInterface
                fun onAvatarError(msg: String) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Avatar error: $msg", Toast.LENGTH_LONG).show()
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

            val lowRamFlag = if (prefs.lowRamMode) "1" else "0"
            val avatarParam = if (customVrmFile.exists()) {
                "&avatar=" + Uri.encode("https://appassets.androidplatform.net/custom/avatar.vrm")
            } else {
                ""
            }
            loadUrl("https://appassets.androidplatform.net/assets/web/index.html?lowRam=$lowRamFlag$avatarParam")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnSettings.setOnClickListener { showSettingsDialog(firstRun = false) }

        binding.btnResetCamera.setOnClickListener {
            binding.webView.evaluateJavascript(
                "window.rikoViewer && window.rikoViewer.resetCamera();",
                null
            )
        }

        binding.btnLoadVrm.setOnClickListener {
            vrmPickerLauncher.launch(arrayOf("*/*"))
        }

        binding.btnLoadVrm.setOnLongClickListener {
            if (customVrmFile.exists()) {
                customVrmFile.delete()
                binding.webView.evaluateJavascript(
                    "window.rikoViewer && window.rikoViewer.loadAvatar('./sample_avatar.vrm');",
                    null
                )
                Toast.makeText(this, "Reverted to default Riko VRM", Toast.LENGTH_SHORT).show()
            }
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
        setStatus(getString(R.string.status_connecting), R.color.accent_purple)
        audioEngine.startPlayback()
        liveClient.connect(key, prefs.model, prefs.voice, prefs.systemPrompt)
    }

    private fun disconnectLive() {
        isMicActive = false
        audioEngine.stopRecording()
        audioEngine.stopPlayback()
        liveClient.disconnect()
        refreshStatusUi()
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

    private fun importCustomVrm(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                customVrmFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            }
            val url = "https://appassets.androidplatform.net/custom/avatar.vrm?t=${System.currentTimeMillis()}"
            binding.webView.evaluateJavascript(
                "window.rikoViewer && window.rikoViewer.loadAvatar('$url');",
                null
            )
            Toast.makeText(this, "Loaded custom VRM avatar", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to import VRM: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showSettingsDialog(firstRun: Boolean) {
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val etApiKey = view.findViewById<EditText>(R.id.etApiKey)
        val spModel = view.findViewById<Spinner>(R.id.spModel)
        val spVoice = view.findViewById<Spinner>(R.id.spVoice)
        val etPrompt = view.findViewById<EditText>(R.id.etSystemPrompt)
        val swLowRam = view.findViewById<SwitchMaterial>(R.id.swLowRam)
        val swPushToTalk = view.findViewById<SwitchMaterial>(R.id.swPushToTalk)
        val btnResetPrompt = view.findViewById<Button>(R.id.btnResetPrompt)

        etApiKey.setText(prefs.apiKey)
        etPrompt.setText(prefs.systemPrompt)
        swLowRam.isChecked = prefs.lowRamMode
        swPushToTalk.isChecked = prefs.pushToTalk

        spModel.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            Prefs.SUPPORTED_MODELS
        )
        val modelIdx = Prefs.SUPPORTED_MODELS.indexOf(prefs.model).coerceAtLeast(0)
        spModel.setSelection(modelIdx)

        spVoice.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            Prefs.SUPPORTED_VOICES
        )
        val voiceIdx = Prefs.SUPPORTED_VOICES.indexOf(prefs.voice).coerceAtLeast(0)
        spVoice.setSelection(voiceIdx)

        btnResetPrompt.setOnClickListener {
            etPrompt.setText(Prefs.DEFAULT_SYSTEM_PROMPT)
        }

        AlertDialog.Builder(this)
            .setTitle(if (firstRun) "Setup Gemini Live for Riko" else "Riko Settings")
            .setView(view)
            .setPositiveButton("Save & Connect") { _, _ ->
                prefs.apiKey = etApiKey.text.toString()
                prefs.model = spModel.selectedItem.toString()
                prefs.voice = spVoice.selectedItem.toString()
                prefs.systemPrompt = etPrompt.text.toString().ifBlank { Prefs.DEFAULT_SYSTEM_PROMPT }
                prefs.lowRamMode = swLowRam.isChecked
                prefs.pushToTalk = swPushToTalk.isChecked

                binding.webView.evaluateJavascript(
                    "window.rikoViewer && window.rikoViewer.setLowRamMode(${prefs.lowRamMode});",
                    null
                )
                if (prefs.apiKey.isNotBlank()) {
                    connectLiveIfReady(startMic = false)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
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
            if (currentRikoTurn.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append("Riko: ").append(currentRikoTurn)
            }
        }
        binding.transcriptText.text = display.ifBlank {
            "Tap the Mic button to talk with Riko, or type below."
        }
        binding.transcriptScroll.post {
            binding.transcriptScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    // ── GeminiLiveClient.Listener ──

    override fun onConnected() {
        runOnUiThread {
            if (isMicActive) {
                if (!audioEngine.startRecording()) {
                    isMicActive = false
                    Toast.makeText(this, "Mic failed to start", Toast.LENGTH_SHORT).show()
                }
            }
            refreshStatusUi()
        }
    }

    override fun onAudioReceived(pcm24kBytes: ByteArray) {
        audioEngine.enqueuePcm24k(pcm24kBytes)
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
            currentRikoTurn.append(text)
            renderTranscript()
        }
    }

    override fun onInterrupted() {
        audioEngine.interruptPlayback()
        runOnUiThread {
            if (currentRikoTurn.isNotEmpty()) {
                appendLine("Riko: ${currentRikoTurn.toString().trim()} [interrupted]")
                currentRikoTurn.clear()
            }
            renderTranscript()
        }
    }

    override fun onTurnComplete() {
        runOnUiThread {
            if (currentUserTurn.isNotEmpty()) {
                appendLine("You: ${currentUserTurn.toString().trim()}")
                currentUserTurn.clear()
            }
            if (currentRikoTurn.isNotEmpty()) {
                appendLine("Riko: ${currentRikoTurn.toString().trim()}")
                currentRikoTurn.clear()
            }
            renderTranscript()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            isMicActive = false
            audioEngine.stopRecording()
            setStatus("Error: $message", R.color.accent_red)
            binding.btnMic.setImageResource(R.drawable.ic_mic_off)
            Toast.makeText(this, "Gemini Live error: $message", Toast.LENGTH_LONG).show()
        }
    }

    override fun onClosed(reason: String) {
        runOnUiThread {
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
        audioEngine.release()
        liveClient.disconnect()
        binding.webView.destroy()
        super.onDestroy()
    }
}
