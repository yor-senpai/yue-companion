package com.uacompanion.riko

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated offline Three.js GLSL Volumetric Purple Nebula Orb controller.
 * Falls back transparently to native JarvisOrbView if WebGL fails or crashes,
 * without ever interrupting Gemini Live voice or chat.
 */
class YueOrbWebController(
    private val context: Context,
    private val prefs: Prefs,
    private val container: FrameLayout,
    private val onFallbackChanged: (useNativeFallback: Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private val levelPending = AtomicBoolean(false)

    @Volatile
    private var pendingAudioLevel = 0f

    @Volatile
    private var isOrbReady = false

    @Volatile
    private var isCrashed = false

    @Volatile
    private var isVisible = true

    @Volatile
    private var isPaused = false

    @Volatile
    private var lastState = VoiceSessionState.IDLE

    fun ensureInitialized() {
        if (isCrashed || webView != null) return
        onFallbackChanged(true) // Show native nebula backdrop until WebGL first frame succeeds
        initializeWebView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initializeWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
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
            addJavascriptInterface(OrbBridge(), "AndroidBridge")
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
                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.didCrash() ?: true
                    } else {
                        true
                    }
                    handleFailure(if (didCrash) "Orb WebGL crashed" else "Orb WebGL reclaimed for RAM")
                    return true
                }
            }
        }
        webView = wv
        container.removeAllViews()
        container.addView(wv)

        val profile = Uri.encode(prefs.orbProfile)
        val reduced = if (prefs.reducedMotion) 1 else 0
        wv.loadUrl("https://appassets.androidplatform.net/assets/web/orb.html?profile=$profile&reduced=$reduced")
    }

    private fun handleFailure(reason: String) {
        isOrbReady = false
        isCrashed = true
        prefs.recordCrashReport("OrbWebView", reason)
        mainHandler.post {
            webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                try {
                    wv.destroy()
                } catch (_: Exception) {
                }
            }
            webView = null
            container.visibility = View.GONE
            onFallbackChanged(true)
        }
    }

    fun setVisibleAndPaused(visible: Boolean, paused: Boolean) {
        isVisible = visible
        isPaused = paused
        val shouldRun = visible && !paused
        if (!visible || isCrashed) {
            container.visibility = View.GONE
        } else if (isOrbReady) {
            container.visibility = View.VISIBLE
        }
        webView?.let { wv ->
            if (!shouldRun) wv.onPause() else wv.onResume()
            wv.evaluateJavascript("window.yueOrb && window.yueOrb.setPaused(${!shouldRun});", null)
        }
    }

    fun setSessionState(state: VoiceSessionState) {
        lastState = state
        if (!isOrbReady || isCrashed) return
        val orbState = when (state) {
            VoiceSessionState.LISTENING -> "LISTENING"
            VoiceSessionState.WAKE_WORD_DETECTED -> "LISTENING"
            VoiceSessionState.USER_SPEAKING -> "USER_SPEAKING"
            VoiceSessionState.CONNECTING,
            VoiceSessionState.RECONNECTING,
            VoiceSessionState.PROCESSING -> "THINKING"
            VoiceSessionState.YUE_SPEAKING -> "SPEAKING"
            VoiceSessionState.ERROR -> "ERROR"
            VoiceSessionState.STOPPING -> "DISCONNECTED"
            VoiceSessionState.CONNECTED -> "CONNECTED"
            VoiceSessionState.IDLE -> "IDLE"
        }
        webView?.evaluateJavascript("window.yueOrb && window.yueOrb.setState('$orbState');", null)
    }

    fun setAudioLevel(level: Float) {
        if (!isOrbReady || isCrashed || !isVisible || isPaused) return
        pendingAudioLevel = level
        if (levelPending.compareAndSet(false, true)) {
            mainHandler.post {
                levelPending.set(false)
                val fmt = String.format(Locale.US, "%.3f", pendingAudioLevel.coerceIn(0f, 1f))
                webView?.evaluateJavascript("window.yueOrb && window.yueOrb.setAudioLevel($fmt);", null)
            }
        }
    }

    fun setProfile(profile: String) {
        if (!isOrbReady || isCrashed) return
        val safe = JSONObject.quote(profile.lowercase(Locale.US))
        webView?.evaluateJavascript("window.yueOrb && window.yueOrb.setProfile($safe);", null)
    }

    fun setReducedMotion(reduced: Boolean) {
        if (!isOrbReady || isCrashed) return
        webView?.evaluateJavascript("window.yueOrb && window.yueOrb.setReducedMotion($reduced);", null)
    }

    fun dispose() {
        isOrbReady = false
        webView?.let { wv ->
            try {
                wv.evaluateJavascript("window.yueOrb && window.yueOrb.setPaused(true);", null)
            } catch (_: Exception) {
            }
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.destroy()
        }
        webView = null
    }

    private inner class OrbBridge {
        @JavascriptInterface
        fun onOrbReady(@Suppress("UNUSED_PARAMETER") profile: String) {
            isOrbReady = true
            isCrashed = false
            mainHandler.post {
                container.visibility = if (isVisible) View.VISIBLE else View.GONE
                onFallbackChanged(false)
                setSessionState(lastState)
                setReducedMotion(prefs.reducedMotion)
                setVisibleAndPaused(isVisible, isPaused)
            }
        }

        @JavascriptInterface
        fun onOrbError(message: String) {
            handleFailure(message)
        }
    }
}
