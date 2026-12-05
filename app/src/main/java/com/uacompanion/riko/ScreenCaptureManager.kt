package com.uacompanion.riko

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * User-authorized Screen Capture + OCR / Gemini Vision screen understanding manager.
 * Requires explicit Android MediaProjection user consent and foreground service.
 */
object ScreenCaptureManager {

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var consentResultCode: Int = Activity.RESULT_CANCELED

    @Volatile
    private var consentDataIntent: Intent? = null

    val hasConsent: Boolean
        get() = consentResultCode == Activity.RESULT_OK && consentDataIntent != null

    fun saveConsent(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK && data != null) {
            consentResultCode = resultCode
            consentDataIntent = Intent(data)
        }
    }

    fun clearConsent() {
        consentResultCode = Activity.RESULT_CANCELED
        consentDataIntent = null
    }

    fun captureAndAnalyze(context: Context, prefs: Prefs, question: String): AgentActionResult {
        val accTree = YueAccessibilityService.instance?.inspectScreenSummary()
        val canProject = hasConsent && prefs.screenReadingEnabled && YueAgentForegroundService.isRunning

        if (!canProject) {
            if (!accTree.isNullOrBlank()) {
                prefs.appendActionLog("Screen Read", "Inspected via Accessibility tree")
                return AgentActionResult(
                    success = true,
                    orbNodeKey = "APPS",
                    badgeText = "Screen Read (UI Tree)",
                    toolResponse = "Accessibility UI inspection (grant Screen Reading toggle for full visual OCR screenshot):\n$accTree"
                )
            }
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Screen Reading Off",
                toolResponse = "Screen Reading permission is not granted yet. Ask the user to enable 'Screen reading' in the top-right Settings menu or grant Accessibility Screen Control."
            )
        }

        val jpegBytes = captureSingleScreenJpeg(context)
        if (jpegBytes == null) {
            if (!accTree.isNullOrBlank()) {
                return AgentActionResult(
                    success = true,
                    orbNodeKey = "APPS",
                    badgeText = "UI Tree fallback",
                    toolResponse = "MediaProjection frame timed out; Accessibility UI elements:\n$accTree"
                )
            }
            return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Capture failed",
                toolResponse = "Could not capture screen frame. User may need to re-authorize Screen reading in Settings."
            )
        }

        val visionResult = analyzeWithGeminiVision(prefs.apiKey, jpegBytes, question, accTree)
        prefs.appendActionLog("Screen Vision", "Analyzed ${jpegBytes.size / 1024}KB frame")
        return AgentActionResult(
            success = true,
            orbNodeKey = "WEB",
            badgeText = "Screen OCR Ready",
            toolResponse = visionResult
        )
    }

    private fun captureSingleScreenJpeg(context: Context): ByteArray? {
        val data = consentDataIntent ?: return null
        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val scale = if (metrics.widthPixels > 720) 720f / metrics.widthPixels else 1f
        val width = (metrics.widthPixels * scale).toInt().coerceAtLeast(360)
        val height = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)
        val density = metrics.densityDpi

        var projection: MediaProjection? = null
        var reader: ImageReader? = null
        var vDisplay: VirtualDisplay? = null
        val outRef = AtomicReference<ByteArray?>(null)
        val latch = CountDownLatch(1)

        try {
            projection = mpm.getMediaProjection(consentResultCode, Intent(data)) ?: return null
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                if (outRef.get() != null) return@setOnImageAvailableListener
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
                    cropped.compress(Bitmap.CompressFormat.JPEG, 76, baos)
                    cropped.recycle()
                    outRef.set(baos.toByteArray())
                } catch (_: Exception) {
                } finally {
                    image.close()
                    latch.countDown()
                }
            }, Handler(Looper.getMainLooper()))

            vDisplay = projection.createVirtualDisplay(
                "YueScreenRead",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
            latch.await(2600L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            return null
        } finally {
            try {
                vDisplay?.release()
            } catch (_: Exception) {
            }
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            try {
                projection?.stop()
            } catch (_: Exception) {
            }
        }
        return outRef.get()
    }

    private fun analyzeWithGeminiVision(
        apiKey: String,
        jpegBytes: ByteArray,
        question: String,
        accTree: String?
    ): String {
        if (apiKey.isBlank()) {
            return accTree ?: "Screenshot captured (${jpegBytes.size} bytes), but Gemini API key is missing for OCR."
        }
        return try {
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val prompt = buildString {
                appendLine("Analyze this Android phone screenshot accurately.")
                appendLine("1. Extract key visible text (OCR) and describe the open app & clickable UI controls.")
                if (question.isNotBlank()) {
                    appendLine("2. Directly answer the user's question: $question")
                }
                if (!accTree.isNullOrBlank()) {
                    appendLine("\nAccessibility context:\n${accTree.take(1200)}")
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

            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()

            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return "Screenshot captured, Gemini Vision HTTP ${resp.code}. Accessibility fallback:\n${accTree.orEmpty()}"
                }
                val text = JSONObject(raw)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text", "")
                    .orEmpty()
                text.ifBlank { accTree ?: "No readable screen content detected." }
            }
        } catch (e: Exception) {
            "Vision error (${e.message}). Accessibility fallback:\n${accTree.orEmpty()}"
        }
    }
}
