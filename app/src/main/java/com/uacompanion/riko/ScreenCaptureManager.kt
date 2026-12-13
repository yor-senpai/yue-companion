package com.uacompanion.riko

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

enum class ScreenReadingSessionState {
    OFF,
    PERMISSION_REQUIRED_AFTER_RESTART,
    SESSION_ACTIVE
}

/**
 * User-authorized Screen Capture + OCR / Gemini Vision screen understanding manager.
 * Properly retains a single registered MediaProjection session for Android 14+ compatibility
 * without misusing one-shot resultData tokens across multiple captures.
 */
object ScreenCaptureManager {

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    private val projectionLock = Any()

    @Volatile
    private var consentResultCode: Int = Activity.RESULT_CANCELED

    @Volatile
    private var consentDataIntent: Intent? = null

    @Volatile
    private var activeProjection: MediaProjection? = null

    @Volatile
    private var activeProjectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var persistentDisplay: VirtualDisplay? = null

    @Volatile
    private var persistentReader: ImageReader? = null

    @Volatile
    private var latestFrameJpeg: ByteArray? = null

    @Volatile
    private var latestFrameTimestampMs: Long = 0L

    @Volatile
    private var lastCaptureError: String = ""

    @Volatile
    var onSessionStateChanged: ((Boolean) -> Unit)? = null

    val hasConsent: Boolean
        get() = activeProjection != null || (consentResultCode == Activity.RESULT_OK && consentDataIntent != null)

    fun hasActiveSession(): Boolean = activeProjection != null && YueAgentForegroundService.isProjectionForegroundActive

    fun sessionState(prefs: Prefs): ScreenReadingSessionState {
        return when {
            !prefs.screenReadingEnabled -> ScreenReadingSessionState.OFF
            hasActiveSession() -> ScreenReadingSessionState.SESSION_ACTIVE
            else -> ScreenReadingSessionState.PERMISSION_REQUIRED_AFTER_RESTART
        }
    }

    fun saveConsent(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            synchronized(projectionLock) {
                stopProjectionLocked()
                consentResultCode = resultCode
                consentDataIntent = Intent(data)
                lastCaptureError = ""
            }
            onSessionStateChanged?.invoke(true)
        }
    }

    /**
     * Promotes pending MediaProjection consent into a registered persistent session once the
     * FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION service is active. Required for Android 14+.
     */
    fun activateSessionAsync(
        context: Context,
        resultCode: Int,
        data: Intent?,
        onDone: (Boolean, String?) -> Unit
    ) {
        saveConsent(resultCode, data)
        Thread {
            val fgsOk = YueAgentForegroundService.startForProjectionAndWait(context, 1800L)
            if (!fgsOk) {
                onDone(false, "Foreground service for Screen Reading did not start in time.")
                return@Thread
            }
            val proj = ensureActiveProjection(context)
            if (proj != null) {
                onSessionStateChanged?.invoke(true)
                onDone(true, null)
            } else {
                onSessionStateChanged?.invoke(false)
                onDone(false, lastCaptureError.ifBlank { "Unable to initialize MediaProjection session." })
            }
        }.start()
    }

    fun clearConsent() {
        stopProjectionSession()
    }

    fun stopProjectionSession() {
        val hadSession: Boolean
        synchronized(projectionLock) {
            hadSession = activeProjection != null || consentDataIntent != null
            consentResultCode = Activity.RESULT_CANCELED
            consentDataIntent = null
            stopProjectionLocked()
        }
        if (hadSession) {
            onSessionStateChanged?.invoke(false)
        }
    }

    private fun stopProjectionLocked() {
        releaseVirtualDisplayLocked()
        val proj = activeProjection
        val cb = activeProjectionCallback
        activeProjection = null
        activeProjectionCallback = null
        latestFrameJpeg = null
        latestFrameTimestampMs = 0L
        if (proj != null) {
            if (cb != null) {
                try {
                    proj.unregisterCallback(cb)
                } catch (_: Exception) {
                }
            }
            try {
                proj.stop()
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseVirtualDisplayLocked() {
        try {
            persistentDisplay?.release()
        } catch (_: Exception) {
        }
        persistentDisplay = null
        try {
            persistentReader?.setOnImageAvailableListener(null, null)
            persistentReader?.close()
        } catch (_: Exception) {
        }
        persistentReader = null
    }

    private fun ensureActiveProjection(context: Context): MediaProjection? {
        synchronized(projectionLock) {
            activeProjection?.let { existing ->
                ensurePersistentVirtualDisplayLocked(context, existing)
                return existing
            }
            val code = consentResultCode
            val data = consentDataIntent ?: return null
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                ?: return null
            if (!YueAgentForegroundService.isProjectionForegroundActive) {
                if (!YueAgentForegroundService.startForProjectionAndWait(context, 1600L)) {
                    lastCaptureError = "Screen Reading foreground service is not active."
                    return null
                }
            }
            return try {
                val proj = mpm.getMediaProjection(code, Intent(data)) ?: return null
                // Consume single-use consent intent once converted into active MediaProjection
                consentResultCode = Activity.RESULT_CANCELED
                consentDataIntent = null

                val cb = object : MediaProjection.Callback() {
                    override fun onStop() {
                        synchronized(projectionLock) {
                            releaseVirtualDisplayLocked()
                            if (activeProjection === proj) {
                                activeProjection = null
                                activeProjectionCallback = null
                            }
                            consentResultCode = Activity.RESULT_CANCELED
                            consentDataIntent = null
                            latestFrameJpeg = null
                            latestFrameTimestampMs = 0L
                        }
                        YueAgentForegroundService.stopProjectionOnly(context.applicationContext)
                        onSessionStateChanged?.invoke(false)
                    }
                }
                proj.registerCallback(cb, Handler(Looper.getMainLooper()))
                activeProjection = proj
                activeProjectionCallback = cb
                lastCaptureError = ""
                ensurePersistentVirtualDisplayLocked(context, proj)
                proj
            } catch (e: Exception) {
                lastCaptureError = e.message ?: "MediaProjection init failed"
                consentResultCode = Activity.RESULT_CANCELED
                consentDataIntent = null
                null
            }
        }
    }

    private fun ensurePersistentVirtualDisplayLocked(context: Context, projection: MediaProjection) {
        if (persistentDisplay != null && persistentReader != null) return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val scale = if (metrics.widthPixels > 720) 720f / metrics.widthPixels else 1f
        val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(360)
        val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val bmp = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                bmp.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                bmp.recycle()

                val baos = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                cropped.recycle()
                latestFrameJpeg = baos.toByteArray()
                latestFrameTimestampMs = System.currentTimeMillis()
            } catch (e: Exception) {
                lastCaptureError = e.message ?: "Image decode failed"
            } finally {
                image.close()
            }
        }, Handler(Looper.getMainLooper()))

        val vDisplay = projection.createVirtualDisplay(
            "YueScreenShare",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )
        persistentReader = reader
        persistentDisplay = vDisplay
    }

    fun captureAndAnalyze(context: Context, prefs: Prefs, question: String): AgentActionResult {
        val accEnabled = YueAccessibilityService.isEnabled(context)
        val accSvc = YueAccessibilityService.instance
        val accTree = accSvc?.inspectScreenSummary()
        val state = sessionState(prefs)

        if (state != ScreenReadingSessionState.SESSION_ACTIVE) {
            val diagNote = when {
                !prefs.screenReadingEnabled && accTree.isNullOrBlank() ->
                    "Screen Reading is Off in Settings."
                prefs.screenReadingEnabled && !hasActiveSession() ->
                    "Screen Reading preference is saved ON, but Android requires fresh Screen Capture authorization after app restart. Open Settings -> tap 'Re-authorize Screen Capture'."
                else -> "Screen Capture session inactive."
            }
            if (!accTree.isNullOrBlank()) {
                prefs.appendActionLog("Screen Read", "Accessibility UI tree")
                return AgentActionResult(
                    success = true,
                    orbNodeKey = "APPS",
                    badgeText = "Screen Read (UI Tree)",
                    toolResponse = "$diagNote\n\nLive Accessibility UI inspection:\n$accTree"
                )
            }
            val accHint = if (accEnabled && accSvc == null) {
                " Accessibility permission is enabled in Android but service binding is waiting — re-open Settings if unresponsive."
            } else if (!accEnabled) {
                " Screen Control (Accessibility) is also Off."
            } else {
                ""
            }
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = if (prefs.screenReadingEnabled) "Re-auth Needed" else "Screen Reading Off",
                toolResponse = "$diagNote$accHint Never pretend you can see the screen when both Screen Reading and Accessibility UI access are unavailable."
            )
        }

        val startMs = System.currentTimeMillis()
        val jpegBytes = captureSingleScreenJpeg(context)
        if (jpegBytes == null) {
            if (!accTree.isNullOrBlank()) {
                return AgentActionResult(
                    success = true,
                    orbNodeKey = "APPS",
                    badgeText = "UI Tree fallback",
                    toolResponse = "MediaProjection capture failed (${lastCaptureError.ifBlank { "re-authorize in Settings" }}); fallback Accessibility UI elements:\n$accTree"
                )
            }
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Capture failed",
                toolResponse = "Could not capture screen frame (${lastCaptureError.ifBlank { "session ended" }}). Ask the user to tap 'Re-authorize Screen Capture' in Settings."
            )
        }

        val onDeviceOcr = runOnDeviceOcr(jpegBytes)
        val combinedContext = analyzeWithGeminiVision(prefs.apiKey, prefs.textModel, jpegBytes, question, accTree, onDeviceOcr)
        PipelineMetricsTracker.recordStageLatency("screen_ocr", System.currentTimeMillis() - startMs)
        prefs.appendActionLog("Screen Vision", "Analyzed ${jpegBytes.size / 1024}KB frame + OCR")
        return AgentActionResult(
            success = true,
            orbNodeKey = "WEB",
            badgeText = "Screen OCR Ready",
            toolResponse = combinedContext
        )
    }

    private fun runOnDeviceOcr(jpegBytes: ByteArray): String {
        val bmp = try {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
        } catch (_: Exception) {
            null
        } ?: return ""

        return try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val input = InputImage.fromBitmap(bmp, 0)
            val visionText = Tasks.await(recognizer.process(input), 2200L, TimeUnit.MILLISECONDS)
            recognizer.close()
            visionText?.text?.trim()?.take(1800).orEmpty()
        } catch (_: Exception) {
            ""
        } finally {
            try {
                bmp.recycle()
            } catch (_: Exception) {
            }
        }
    }

    private fun captureSingleScreenJpeg(context: Context): ByteArray? {
        ensureActiveProjection(context) ?: return null
        val waitUntil = System.currentTimeMillis() + 1800L
        while (System.currentTimeMillis() < waitUntil) {
            val frame = latestFrameJpeg
            val ageMs = System.currentTimeMillis() - latestFrameTimestampMs
            if (frame != null && ageMs <= 4500L) {
                return frame
            }
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return latestFrameJpeg
    }

    private fun analyzeWithGeminiVision(
        apiKey: String,
        preferredModel: String,
        jpegBytes: ByteArray,
        question: String,
        accTree: String?,
        onDeviceOcr: String
    ): String {
        val localSummary = buildString {
            if (onDeviceOcr.isNotBlank()) {
                appendLine("On-Device OCR Text:")
                appendLine(onDeviceOcr)
            }
            if (!accTree.isNullOrBlank()) {
                appendLine("Accessibility UI Elements:")
                appendLine(accTree.take(1200))
            }
        }.trim()

        if (apiKey.isBlank()) {
            return localSummary.ifBlank { "Screenshot captured (${jpegBytes.size} bytes), but Gemini API key is missing." }
        }
        return try {
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val prompt = buildString {
                appendLine("Analyze this Android phone screenshot accurately.")
                appendLine("1. Identify the current open app, extract important visible text, and list clickable controls.")
                if (question.isNotBlank()) {
                    appendLine("2. Directly answer the user's question: $question")
                }
                if (onDeviceOcr.isNotBlank()) {
                    appendLine("\nOn-device OCR extract:\n${onDeviceOcr.take(1000)}")
                }
                if (!accTree.isNullOrBlank()) {
                    appendLine("\nAccessibility context:\n${accTree.take(1000)}")
                }
            }

            val parts = JSONArray()
                .put(JSONObject().put("text", prompt))
                .put(
                    JSONObject().put(
                        "inlineData",
                        JSONObject()
                            .put("mimeType", "image/jpeg")
                            .put("data", b64)
                    )
                )
            val body = JSONObject().put(
                "contents",
                JSONArray().put(JSONObject().put("parts", parts))
            )

            val candidates = GeminiModelCatalog.resolveTextModelCandidates(apiKey, preferredModel)
            var lastHttp = 0
            for (modelName in candidates) {
                val cleanModel = modelName.removePrefix("models/")
                val req = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/models/$cleanModel:generateContent?key=$apiKey")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val parsedText = http.newCall(req).execute().use { resp ->
                    lastHttp = resp.code
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (resp.code == 404) return@use null
                        return@use ""
                    }
                    JSONObject(raw)
                        .optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        .orEmpty()
                }
                if (parsedText == null) continue
                if (parsedText.isNotBlank()) {
                    return if (onDeviceOcr.isNotBlank()) {
                        "$parsedText\n\n[On-Device OCR]\n${onDeviceOcr.take(800)}"
                    } else {
                        parsedText
                    }
                }
                break
            }
            if (localSummary.isNotBlank()) {
                "Screen Reading (Gemini Vision HTTP $lastHttp fallback):\n$localSummary"
            } else {
                "Screenshot captured (${jpegBytes.size} bytes), but Gemini Vision returned HTTP $lastHttp."
            }
        } catch (e: Exception) {
            if (localSummary.isNotBlank()) "Vision error (${e.message}). Local OCR/UI fallback:\n$localSummary"
            else "Vision error (${e.message}). No readable screen text detected."
        }
    }
}
