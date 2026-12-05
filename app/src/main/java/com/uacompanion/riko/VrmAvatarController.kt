package com.uacompanion.riko

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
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

/**
 * Isolated modular controller for Yue's optional 3D VRM avatar renderer.
 * Never initialized when disabled; handles missing files, GPU failures,
 * model validation, quality adaptation, and lip-sync without affecting voice.
 */
class VrmAvatarController(
    private val context: Context,
    private val prefs: Prefs,
    private val container: FrameLayout,
    private val onStatusUpdate: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var emptyStateView: TextView? = null
    private val dispatchPending = AtomicBoolean(false)

    @Volatile
    private var pendingMouthLevel = 0f

    @Volatile
    private var isPaused = false

    @Volatile
    private var isViewerReady = false

    @Volatile
    private var lastLoadedModelKey = ""

    @Volatile
    var lastTelemetrySummary: String = "3D VRM Disabled (Using Rox Orb)"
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

    fun syncEnabledState() {
        if (prefs.vrmEnabled) {
            ensureInitializedAndLoad()
        } else {
            dispose()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun ensureInitializedAndLoad() {
        container.visibility = View.VISIBLE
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
                }
            }
            webView = wv
            container.addView(wv)
        } else {
            hideEmptyFallback()
        }

        val targetModelUrl = if (prefs.useCustomVrm && customVrmFile().exists()) {
            "https://appassets.androidplatform.net/custom/custom_avatar.vrm"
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
            val q = prefs.vrmQuality.name
            val encodedAvatar = Uri.encode(targetModelUrl)
            val encodedName = Uri.encode(targetName)
            val pageUrl =
                "https://appassets.androidplatform.net/assets/web/index.html" +
                    "?quality=$q&deviceTier=${cap.tier.name}&lowMem=${if (cap.isLowMemory) 1 else 0}" +
                    "&thermal=${cap.thermalSeverity}&avatar=$encodedAvatar&avatarName=$encodedName"
            webView?.loadUrl(pageUrl)
        } else if (modelKey != lastLoadedModelKey) {
            // Never reload the same VRM model unnecessarily
            lastLoadedModelKey = modelKey
            val safeUrl = JSONObject.quote(targetModelUrl)
            val safeName = JSONObject.quote(targetName)
            webView?.evaluateJavascript(
                "window.yueViewer && window.yueViewer.loadAvatar($safeUrl, $safeName);",
                null
            )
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
            lastLoadedModelKey = ""
            ensureInitializedAndLoad()
            Result.success("Loaded ${prefs.customVrmName} (${bytes.size / 1024} KB)")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun switchToDefaultModel() {
        prefs.useCustomVrm = false
        if (prefs.vrmEnabled) {
            ensureInitializedAndLoad()
        }
    }

    fun applyQuality(quality: VrmQuality) {
        prefs.vrmQuality = quality
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.applyQuality('${quality.name}');",
            null
        )
    }

    fun setMouthLevel(level: Float, isSpeaking: Boolean) {
        if (!prefs.vrmEnabled || !isViewerReady || isPaused || webView == null) return
        pendingMouthLevel = if (isSpeaking) level else 0f
        if (dispatchPending.compareAndSet(false, true)) {
            mainHandler.post {
                dispatchPending.set(false)
                val formatted = String.format(Locale.US, "%.4f", pendingMouthLevel)
                webView?.evaluateJavascript(
                    "window.yueViewer && window.yueViewer.setMouthLevel($formatted);",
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
        if (!prefs.vrmEnabled || !isViewerReady) return
        val cap = DeviceCapability.inspect(context, maxWebGlTextureSize, gpuRendererName)
        webView?.evaluateJavascript(
            "window.yueViewer && window.yueViewer.setSystemPressure(${cap.thermalSeverity}, ${cap.isLowMemory});",
            null
        )
    }

    fun dispose() {
        isViewerReady = false
        lastLoadedModelKey = ""
        webView?.let { wv ->
            try {
                wv.evaluateJavascript("window.yueViewer && window.yueViewer.setPaused(true);", null)
            } catch (_: Exception) {
            }
            container.removeView(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        webView = null
        hideEmptyFallback()
        container.visibility = View.GONE
        lastTelemetrySummary = "3D VRM Disabled (Using Rox Orb)"
        onStatusUpdate(lastTelemetrySummary)
    }

    private fun showEmptyFallback(message: String) {
        webView?.visibility = View.GONE
        container.visibility = View.VISIBLE
        val tv = emptyStateView ?: TextView(context).apply {
            setTextColor(android.graphics.Color.parseColor("#99C4B4"))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(48, 24, 48, 24)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            emptyStateView = this
            container.addView(this)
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
            lastTelemetrySummary = "VRM Ready: $name (${prefs.vrmQuality.title})"
            mainHandler.post { hideEmptyFallback() }
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onAvatarError(message: String) {
            isViewerReady = false
            prefs.recordCrashReport("VrmRenderer", message)
            lastTelemetrySummary = "VRM Error: $message"
            mainHandler.post {
                showEmptyFallback("3D VRM unavailable ($message).\nVoice & Assistant still work normally.")
            }
            onStatusUpdate(lastTelemetrySummary)
        }

        @JavascriptInterface
        fun onGpuCapabilities(maxTex: Int, renderer: String) {
            maxWebGlTextureSize = maxTex
            gpuRendererName = renderer
        }

        @JavascriptInterface
        fun onTelemetry(json: String) {
            try {
                val obj = JSONObject(json)
                val fps = obj.optInt("fps", 0)
                val tier = obj.optString("activeTier", prefs.vrmQuality.title)
                val draws = obj.optInt("drawCalls", 0)
                lastTelemetrySummary = "VRM $tier • ${fps} FPS • Draws: $draws"
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun onCrashReport(source: String, msg: String) {
            prefs.recordCrashReport(source, msg)
        }
    }
}
