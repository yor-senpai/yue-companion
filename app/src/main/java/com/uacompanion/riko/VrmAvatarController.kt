package com.uacompanion.riko

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object VrmValidator {
    /**
     * Checks GLB binary magic ("glTF") and presence of VRM extension metadata.
     */
    fun validateVrmHeader(bytes: ByteArray): Pair<Boolean, String> {
        if (bytes.size < 20) return false to "File too small to be a valid VRM model."
        val magic = String(bytes, 0, 4, Charsets.US_ASCII)
        if (magic != "glTF") {
            return false to "Invalid VRM header (expected glTF/GLB binary)."
        }
        val previewLimit = minOf(bytes.size, 262144)
        val asciiWindow = String(bytes, 0, previewLimit, Charsets.ISO_8859_1)
        if (!asciiWindow.contains("VRM", ignoreCase = false) &&
            !asciiWindow.contains("VRMC_vrm", ignoreCase = false)
        ) {
            return false to "GLB file does not declare VRM 0.x or VRM 1.0 extension metadata."
        }
        return true to "Valid VRM model"
    }
}

data class VrmTelemetrySnapshot(
    val activeProfile: String = "BALANCED",
    val liveFps: Int = 0,
    val avgFps: Int = 0,
    val onePercentLowFps: Int = 0,
    val frameDrops: Int = 0,
    val drawCalls: Int = 0,
    val triangles: Int = 0,
    val activeClip: String = "idle_breathing",
    val emotion: String = "calm",
    val avatarName: String = "Yue Default"
)

/**
 * Isolated modular controller for Yue's 3D VRM avatar renderer.
 * Runs in an independent WebView container so WebGL/GPU crashes never block
 * Gemini Live voice, audio playback, or chat, and allows independent recovery/restart.
 */
class VrmAvatarController(
    private val context: Context,
    private val prefs: Prefs,
    initialContainer: FrameLayout,
    private val onStatusUpdate: (String) -> Unit,
    private val onCrashStateChanged: (crashed: Boolean, message: String?) -> Unit = { _, _ -> }
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeContainer: FrameLayout = initialContainer
    private var webView: WebView? = null
    private var emptyStateView: TextView? = null
    private val lipSyncPending = AtomicBoolean(false)

    @Volatile
    private var pendingLipSyncFrame: LipSyncFrame = LipSyncFrame.SILENT

    @Volatile
    private var isPaused = false

    @Volatile
    private var isViewerReady = false

    @Volatile
    private var isRendererCrashed = false

    @Volatile
    private var lastLoadedModelKey = ""

    @Volatile
    private var lastSessionState: VoiceSessionState = VoiceSessionState.IDLE

    @Volatile
    private var lastEmotion: YueEmotion = YueEmotion.CALM

    @Volatile
    var lastTelemetrySummary: String = "3D VRM Ready on Demand"
        private set

    @Volatile
    var latestTelemetry: VrmTelemetrySnapshot = VrmTelemetrySnapshot()
        private set

    @Volatile
    var maxWebGlTextureSize: Int = 2048
        private set

    @Volatile
    var gpuRendererName: String = "Android WebGL"
        private set

    fun customVrmFile(): File {
        val dir = File(context.filesDir, "vrm").apply { mkdirs() }
        return File(dir, "custom_avatar.vrm")
    }

    fun isCrashed(): Boolean = isRendererCrashed

    fun isReady(): Boolean = isViewerReady && !isRendererCrashed

    fun attachToContainer(target: FrameLayout, shouldShow: Boolean) {
        if (activeContainer !== target) {
            webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                target.addView(wv)
            }
            emptyStateView?.let { tv ->
                (tv.parent as? ViewGroup)?.removeView(tv)
                target.addView(tv)
            }
            if (activeContainer !== target) {
                activeContainer.visibility = View.GONE
            }
            activeContainer = target
        }

        if (!shouldShow || !prefs.vrmEnabled) {
            target.visibility = View.GONE
            webView?.evaluateJavascript("window.yueViewer && window.yueViewer.setAvatarVisible(false);", null)
            return
        }

        target.visibility = View.VISIBLE
        if (isRendererCrashed) {
            return
        }
        ensureInitializedAndLoad()
        webView?.evaluateJavascript("window.yueViewer && window.yueViewer.setAvatarVisible(true);", null)
    }

    fun syncEnabledState(shouldShowInActiveContainer: Boolean = false) {
        if (!prefs.vrmEnabled) {
            dispose()
        } else if (shouldShowInActiveContainer) {
            ensureInitializedAndLoad()
        }
    }

    fun restartAvatar() {
        isRendererCrashed = false
        dispose(keepContainerGone = false)
        onCrashStateChanged(false, null)
        if (prefs.vrmEnabled) {
            ensureInitializedAndLoad()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun ensureInitializedAndLoad() {
        if (!prefs.vrmEnabled) {
            activeContainer.visibility = View.GONE
            return
        }
        if (isRendererCrashed) return

        activeContainer.visibility = View.VISIBLE
        if (prefs.useCustomVrm && !customVrmFile().exists()) {
            showEmptyFallback("Custom VRM missing.\nVoice & Assistant remain active — import a .vrm or switch to Default Yue.")
            return
        }

        if (webView == null) {
            hideEmptyFallback()
            val vrmDir = File(context.filesDir, "vrm").apply { mkdirs() }
            val assetLoader = WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
                .addPathHandler("/custom/", WebViewAssetLoader.InternalStoragePathHandler(context, vrmDir))
                .build()

            val wv = WebView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.cacheMode = WebSettings.LOAD_NO_CACHE
                addJavascriptInterface(VrmBridge(), "AndroidBridge")
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView,
                        request: WebResourceRequest
                    ): WebResourceResponse? {
                        return assetLoader.shouldInterceptRequest(request.url)
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?
                    ): Boolean {
                        val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            detail?.didCrash() ?: true
                        } else {
                            true
                        }
                        handleRendererProcessCrash(
                            if (crashed) "WebGL render process crashed" else "WebGL renderer killed to save memory"
                        )
                        return true // Prevent app process crash; voice & chat stay alive!
                    }
                }
            }
            webView = wv
            activeContainer.addView(wv)
        } else {
            hideEmptyFallback()
        }

        val targetModelUrl = if (prefs.useCustomVrm && customVrmFile().exists()) {
            val stamp = customVrmFile().lastModified()
            "https://appassets.androidplatform.net/custom/custom_avatar.vrm?v=$stamp"
        } else {
            "./sample_avatar.vrm"
        }
        val targetName = if (prefs.useCustomVrm && prefs.customVrmName.isNotBlank()) {
            prefs.customVrmName
        } else {
            "Yue Default (sample_avatar.vrm)"
        }

        val modelKey = "$targetModelUrl|$targetName"
        val cap = DeviceCapability.inspect(context, maxWebGlTextureSize, gpuRendererName)

        if (!isViewerReady) {
            lastLoadedModelKey = modelKey
            val q = prefs.vrmQuality.title
            val aaFlag = if (cap.tier != CapabilityTier.LOW || !cap.isLowMemory) 1 else 0
            val encodedAvatar = Uri.encode(targetModelUrl)
            val encodedName = Uri.encode(targetName)
            val pageUrl =
                "https://appassets.androidplatform.net/assets/web/index.html" +
                    "?quality=$q&deviceTier=${cap.tier.name}&lowMem=${if (cap.isLowMemory) 1 else 0}" +
                    "&thermal=${cap.thermalSeverity}&aa=$aaFlag&avatar=$encodedAvatar&avatarName=$encodedName"
            webView?.loadUrl(pageUrl)
        } else if (modelKey != lastLoadedModelKey) {
            lastLoadedModelKey = modelKey
            val safeUrl = JSONObject.quote(targetModelUrl)
            val safeName = JSONObject.quote(targetName)
            webView?.evaluateJavascript(
                "window.yueViewer && window.yueViewer.loadAvatar($safeUrl, $safeName);",
                null
            )
        }
    }

    private fun handleRendererProcessCrash(reason: String) {
        isViewerReady = false
        isRendererCrashed = true
        lastLoadedModelKey = ""
        prefs.recordCrashReport("VrmWebView", reason)
        lastTelemetrySummary = "Avatar Error: $reason"
        mainHandler.post {
            webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                try {
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
            webView = null
            showEmptyFallback("3D Avatar paused ($reason).\nGemini Live voice & chat remain fully operational.")
            onCrashStateChanged(true, reason)
            onStatusUpdate(lastTelemetrySummary)
        }
    }

    fun importAndValidateVrm(inputStream: InputStream, displayName: String): Result<String> {
        return try {
            val bytes = inputStream.readBytes()
            val (valid, msg) = VrmValidator.validateVrmHeader(bytes)
            if (!valid) {
                return Result.failure(IllegalArgumentException(msg))
            }
            val dest = customVrmFile()
            dest.writeBytes(bytes)
            prefs.customVrmName = displayName.ifBlank { "custom_avatar.vrm" }
            prefs.useCustomVrm = true
            prefs.vrmEnabled = true
            isRendererCrashed = false
            lastLoadedModelKey = ""
            ensureInitializedAndLoad()
            Result.success("Loaded ${prefs.customVrmName} (${bytes.size / 1024} KB)")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun switchToDefaultModel() {
        prefs.useCustomVrm = false
        isRendererCrashed = false
        lastLoadedModelKey = ""
        if (prefs.vrmEnabled) {
            ensureInitializedAndLoad()
        }
    }

    fun applyQuality(quality: VrmQuality) {
        prefs.vrmQuality = quality
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.applyQuality('${quality.title}');",
            null
        )
    }

    fun setSessionState(state: VoiceSessionState) {
        lastSessionState = state
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed || webView == null) return
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setSessionState('${state.name}');",
            null
        )
    }

    fun setEmotion(emotion: YueEmotion) {
        lastEmotion = emotion
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed || webView == null) return
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setEmotion('${emotion.wireName}');",
            null
        )
    }

    fun playMotionClip(clipId: String, lockManual: Boolean = true) {
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed || webView == null) return
        val safeClip = JSONObject.quote(clipId)
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.playMotionClip($safeClip, $lockManual);",
            null
        )
    }

    fun triggerGesture(gesture: String) {
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed || webView == null) return
        val safe = JSONObject.quote(gesture)
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.triggerGesture($safe);",
            null
        )
    }

    fun setCameraMode(mode: String) {
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed || webView == null) return
        val safe = JSONObject.quote(mode)
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setCameraMode($safe);",
            null
        )
    }

    fun setLipSyncFrame(frame: LipSyncFrame) {
        if (!prefs.vrmEnabled || !isViewerReady || isPaused || isRendererCrashed || webView == null) return
        pendingLipSyncFrame = frame
        if (lipSyncPending.compareAndSet(false, true)) {
            mainHandler.post {
                lipSyncPending.set(false)
                val f = pendingLipSyncFrame
                val json = String.format(
                    Locale.US,
                    """{"isSpeaking":%b,"rms":%.3f,"aa":%.3f,"ih":%.3f,"ou":%.3f,"ee":%.3f,"oh":%.3f,"jaw":%.3f}""",
                    f.isSpeaking, f.rms, f.aa, f.ih, f.ou, f.ee, f.oh, f.jaw
                )
                webView?.evaluateJavascript(
                    "window.yueViewer && window.yueViewer.setLipSyncData($json);",
                    null
                )
            }
        }
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        webView?.let { wv ->
            if (paused) wv.onPause() else wv.onResume()
            wv.evaluateJavascript("window.yueViewer && window.yueViewer.setPaused($paused);", null)
        }
    }

    fun pushSystemPressure() {
        if (!prefs.vrmEnabled || !isViewerReady || isRendererCrashed) return
        val cap = DeviceCapability.inspect(context, maxWebGlTextureSize, gpuRendererName)
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setSystemPressure(${cap.thermalSeverity}, ${cap.isLowMemory});",
            null
        )
    }

    fun dispose(keepContainerGone: Boolean = true) {
        isViewerReady = false
        lastLoadedModelKey = ""
        webView?.let { wv ->
            try {
                wv.evaluateJavascript("window.yueViewer && window.yueViewer.setPaused(true);", null)
            } catch (_: Exception) {
            }
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        webView = null
        hideEmptyFallback()
        if (keepContainerGone) {
            activeContainer.visibility = View.GONE
        }
        lastTelemetrySummary = if (prefs.vrmEnabled) "3D VRM Standby" else "3D VRM Disabled (Using Yue Orb)"
        onStatusUpdate(lastTelemetrySummary)
    }

    private fun showEmptyFallback(message: String) {
        webView?.visibility = View.GONE
        activeContainer.visibility = View.VISIBLE
        val tv = emptyStateView ?: TextView(context).apply {
            setTextColor(android.graphics.Color.parseColor("#C4A5FF"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(48, 24, 48, 24)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            emptyStateView = this
            activeContainer.addView(this)
        }
        tv.text = message
        tv.visibility = View.VISIBLE
        lastTelemetrySummary = message
        onStatusUpdate(message)
    }

    private fun hideEmptyFallback() {
        emptyStateView?.visibility = View.GONE
        webView?.visibility = View.VISIBLE
    }

    private inner class VrmBridge {
        @JavascriptInterface
        fun onAvatarStatus(status: String) {
            lastTelemetrySummary = "VRM: $status"
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onAvatarReady(name: String, @Suppress("UNUSED_PARAMETER") url: String) {
            isViewerReady = true
            isRendererCrashed = false
            lastTelemetrySummary = "VRM Ready: $name (${prefs.vrmQuality.displayLabel})"
            mainHandler.post {
                hideEmptyFallback()
                onCrashStateChanged(false, null)
                setSessionState(lastSessionState)
                setEmotion(lastEmotion)
            }
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onAvatarError(message: String) {
            isViewerReady = false
            isRendererCrashed = true
            prefs.recordCrashReport("VrmRenderer", message)
            lastTelemetrySummary = "VRM Error: $message"
            mainHandler.post {
                showEmptyFallback("3D VRM unavailable ($message).\nVoice & Assistant still work normally.")
                onCrashStateChanged(true, message)
            }
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onWebGlCapabilities(maxTex: Int, renderer: String) {
            maxWebGlTextureSize = maxTex
            gpuRendererName = renderer
        }

        @JavascriptInterface
        fun onGpuCapabilities(maxTex: Int, renderer: String) {
            onWebGlCapabilities(maxTex, renderer)
        }

        @JavascriptInterface
        fun onRendererTelemetry(json: String) {
            try {
                val obj = JSONObject(json)
                val fps = obj.optInt("liveFps", obj.optInt("fps", 0))
                val avgFps = obj.optInt("avgFps", fps)
                val low1Pct = obj.optInt("onePercentLowFps", fps)
                val prevDrops = latestTelemetry.frameDrops
                val drops = prevDrops + if (fps in 1..23) 1 else 0
                val tier = obj.optString("activeProfileLabel", obj.optString("activeTier", prefs.vrmQuality.displayLabel))
                val draws = obj.optInt("drawCalls", 0)
                val tris = obj.optInt("triangles", 0)
                val clip = obj.optString("activeClip", "idle_breathing")
                val emo = obj.optString("emotion", "calm")
                val name = obj.optString("avatarName", "Yue Default")
                latestTelemetry = VrmTelemetrySnapshot(
                    activeProfile = tier,
                    liveFps = fps,
                    avgFps = avgFps,
                    onePercentLowFps = low1Pct,
                    frameDrops = drops,
                    drawCalls = draws,
                    triangles = tris,
                    activeClip = clip,
                    emotion = emo,
                    avatarName = name
                )
                lastTelemetrySummary = "VRM $tier • ${fps} FPS • Draws: $draws • $clip"
                mainHandler.post { onStatusUpdate(lastTelemetrySummary) }
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onTelemetry(json: String) {
            onRendererTelemetry(json)
        }

        @JavascriptInterface
        fun onBenchmarkComplete(json: String) {
            lastTelemetrySummary = "VRM Benchmark: $json"
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onCrashReport(source: String, msg: String) {
            prefs.recordCrashReport(source, msg)
        }
    }
}
