package com.uacompanion.riko

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GeminiModelInfo(
    val name: String,
    val displayName: String,
    val supportsGenerateContent: Boolean,
    val supportsBidiLive: Boolean,
    val supportsNativeAudio: Boolean
)

enum class GeminiErrorCategory {
    MODEL_NOT_FOUND,
    BAD_REQUEST,
    RATE_LIMITED,
    SERVER_ERROR,
    SERVICE_UNAVAILABLE,
    AUTH_ERROR,
    AUDIO_MODALITY_MISMATCH,
    TRANSIENT_NETWORK
}

data class GeminiClassifiedError(
    val category: GeminiErrorCategory,
    val httpOrWsCode: Int,
    val userMessage: String,
    val shouldRetry: Boolean,
    val shouldFallbackModel: Boolean
)

/**
 * Central Gemini model registry, runtime /v1beta/models discovery, modality validation,
 * and structured error classification (404/400/429/500/503 + WebSocket 1007/1006/1011).
 */
object GeminiModelCatalog {

    const val DEFAULT_TEXT_MODEL = "models/gemini-3.5-flash-lite"
    const val DEFAULT_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"

    val RECOMMENDED_TEXT_MODELS = listOf(
        "models/gemini-3.5-flash-lite",
        "models/gemini-3.5-flash",
        "models/gemini-3.0-flash",
        "models/gemini-2.5-flash-lite",
        "models/gemini-2.5-flash"
    )

    val RECOMMENDED_LIVE_MODELS = listOf(
        "models/gemini-2.5-flash-native-audio-preview-12-2025",
        "models/gemini-2.5-flash-native-audio-preview-09-2025",
        "models/gemini-live-2.5-flash-native-audio",
        "models/gemini-3.1-flash-live-preview"
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val cacheLock = Any()
    private var cachedApiKey = ""
    private var cachedAtMs = 0L
    private var cachedModels: List<GeminiModelInfo> = emptyList()

    fun normalizeModelName(raw: String): String {
        val clean = raw.trim()
        if (clean.isBlank()) return ""
        return if (clean.startsWith("models/")) clean else "models/$clean"
    }

    fun isKnownLiveAudioCapable(modelName: String): Boolean {
        val norm = normalizeModelName(modelName).lowercase(Locale.US)
        if (norm.isBlank()) return false
        synchronized(cacheLock) {
            cachedModels.firstOrNull { it.name.equals(norm, ignoreCase = true) }?.let {
                return it.supportsBidiLive && !isTextOnlyModelName(norm)
            }
        }
        return (norm.contains("native-audio") || norm.contains("-live") || norm.contains("live-preview")) &&
            !isTextOnlyModelName(norm)
    }

    fun isTextOnlyModelName(modelName: String): Boolean {
        val norm = normalizeModelName(modelName).lowercase(Locale.US)
        if (norm.contains("native-audio") || norm.contains("-live")) return false
        return norm.contains("flash-lite") ||
            norm == "models/gemini-2.5-flash" ||
            norm == "models/gemini-3.5-flash" ||
            norm.contains("pro") ||
            norm.contains("embedding") ||
            norm.contains("imagen") ||
            norm.contains("veo")
    }

    /**
     * Parses raw JSON payload from GET /v1beta/models into structured GeminiModelInfo entries.
     */
    fun parseModelsListJson(rawJson: String): List<GeminiModelInfo> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("models") ?: return emptyList()
        val list = ArrayList<GeminiModelInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = normalizeModelName(obj.optString("name", ""))
            if (name.isBlank()) continue
            val display = obj.optString("displayName", name.removePrefix("models/"))
            val methodsArr = obj.optJSONArray("supportedGenerationMethods")
            val methods = HashSet<String>()
            if (methodsArr != null) {
                for (j in 0 until methodsArr.length()) {
                    val m = methodsArr.optString(j, "").trim()
                    if (m.isNotBlank()) methods.add(m)
                }
            }
            val gen = methods.contains("generateContent")
            val bidi = methods.contains("bidiGenerateContent")
            val nativeAudio = bidi && (
                name.contains("native-audio", ignoreCase = true) ||
                    name.contains("-live", ignoreCase = true) ||
                    display.contains("Native Audio", ignoreCase = true) ||
                    display.contains("Live", ignoreCase = true)
                )
            list.add(
                GeminiModelInfo(
                    name = name,
                    displayName = display,
                    supportsGenerateContent = gen,
                    supportsBidiLive = bidi,
                    supportsNativeAudio = nativeAudio
                )
            )
        }
        return list
    }

    /**
     * Fetches and caches currently available models for the user's API key.
     */
    fun discoverModels(apiKey: String, forceRefresh: Boolean = false): List<GeminiModelInfo> {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            if (!forceRefresh && cleanKey == cachedApiKey &&
                cachedModels.isNotEmpty() && (now - cachedAtMs) < 15 * 60 * 1000L
            ) {
                return cachedModels
            }
        }

        val startMs = System.currentTimeMillis()
        val fetched = try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100&key=$cleanKey")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                val elapsed = System.currentTimeMillis() - startMs
                PipelineMetricsTracker.recordStageLatency("gemini_rtt", elapsed)
                if (!resp.isSuccessful) emptyList()
                else parseModelsListJson(resp.body?.string().orEmpty())
            }
        } catch (_: Exception) {
            emptyList()
        }

        if (fetched.isNotEmpty()) {
            synchronized(cacheLock) {
                cachedApiKey = cleanKey
                cachedAtMs = System.currentTimeMillis()
                cachedModels = fetched
            }
        }
        return fetched.ifEmpty {
            synchronized(cacheLock) { cachedModels }
        }
    }

    /**
     * Resolves ordered candidate models for normal Text & Multimodal Vision generateContent.
     * Prioritizes configured preference, then discovered Flash-Lite/Flash models, then safe defaults.
     */
    fun resolveTextModelCandidates(
        apiKey: String,
        preferredModel: String = DEFAULT_TEXT_MODEL
    ): List<String> {
        val discovered = discoverModels(apiKey)
        val genModels = discovered.filter { it.supportsGenerateContent }.map { it.name }
        val result = LinkedHashSet<String>()
        val normPref = normalizeModelName(preferredModel)
        if (normPref.isNotBlank() && !normPref.contains("native-audio", ignoreCase = true)) {
            if (genModels.isEmpty() || genModels.any { it.equals(normPref, ignoreCase = true) }) {
                result.add(normPref)
            }
        }
        for (m in RECOMMENDED_TEXT_MODELS) {
            if (genModels.isEmpty() || genModels.any { it.equals(m, ignoreCase = true) }) {
                result.add(m)
            }
        }
        for (m in genModels) {
            if (m.contains("flash", ignoreCase = true) && !m.contains("native-audio", ignoreCase = true)) {
                result.add(m)
            }
        }
        if (result.isEmpty()) {
            result.addAll(RECOMMENDED_TEXT_MODELS)
        }
        return result.toList()
    }

    /**
     * Validates or resolves a verified Gemini Live BidiGenerateContent native-audio model.
     * Never returns a text-only model like gemini-3.5-flash-lite for AUDIO streaming.
     */
    fun resolveValidatedLiveModel(apiKey: String, configuredModel: String): String {
        val norm = normalizeModelName(configuredModel)
        val discovered = discoverModels(apiKey)
        val liveDiscovered = discovered
            .filter { it.supportsBidiLive && !isTextOnlyModelName(it.name) }
            .map { it.name }

        if (norm.isNotBlank() && !isTextOnlyModelName(norm)) {
            if (liveDiscovered.isEmpty() && isKnownLiveAudioCapable(norm)) {
                return norm
            }
            if (liveDiscovered.any { it.equals(norm, ignoreCase = true) }) {
                return norm
            }
        }

        for (candidate in RECOMMENDED_LIVE_MODELS) {
            if (liveDiscovered.any { it.equals(candidate, ignoreCase = true) }) {
                return candidate
            }
        }
        if (liveDiscovered.isNotEmpty()) {
            return liveDiscovered.firstOrNull { it.contains("native-audio", ignoreCase = true) }
                ?: liveDiscovered.first()
        }
        return DEFAULT_LIVE_MODEL
    }

    fun getLiveModelFallbackList(apiKey: String, failedModel: String): List<String> {
        val failedNorm = normalizeModelName(failedModel)
        val discovered = discoverModels(apiKey)
            .filter { it.supportsBidiLive && !isTextOnlyModelName(it.name) }
            .map { it.name }
        val combined = LinkedHashSet<String>()
        combined.addAll(RECOMMENDED_LIVE_MODELS)
        combined.addAll(discovered)
        return combined.filter { !it.equals(failedNorm, ignoreCase = true) }
    }

    fun classifyError(code: Int, rawMessage: String): GeminiClassifiedError {
        val msg = rawMessage.trim()
        val low = msg.lowercase(Locale.US)
        return when {
            low.contains("content_type_audio") ||
                (code == 1007 && low.contains("not supported for this model")) ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.AUDIO_MODALITY_MISMATCH,
                    httpOrWsCode = code,
                    userMessage = "Selected model does not support Live Native Audio; switching to verified Live Audio model.",
                    shouldRetry = false,
                    shouldFallbackModel = true
                )
            code == 404 || (code == 1007 && low.contains("not found")) ||
                low.contains("no longer available") ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.MODEL_NOT_FOUND,
                    httpOrWsCode = code,
                    userMessage = "Model retired or unavailable (404). Switching to supported model.",
                    shouldRetry = false,
                    shouldFallbackModel = true
                )
            code == 401 || code == 403 || code == 1008 ||
                low.contains("api key") || low.contains("permission_denied") ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.AUTH_ERROR,
                    httpOrWsCode = code,
                    userMessage = "Gemini API key invalid or unauthorized ($code). Check Profile & Memory.",
                    shouldRetry = false,
                    shouldFallbackModel = false
                )
            code == 429 || low.contains("quota") || low.contains("rate limit") || low.contains("resource_exhausted") ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.RATE_LIMITED,
                    httpOrWsCode = 429,
                    userMessage = "Gemini rate limit reached (429). Retrying with backoff…",
                    shouldRetry = true,
                    shouldFallbackModel = false
                )
            code == 503 || low.contains("overloaded") || low.contains("unavailable") ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.SERVICE_UNAVAILABLE,
                    httpOrWsCode = 503,
                    userMessage = "Gemini service temporarily busy (503). Reconnecting…",
                    shouldRetry = true,
                    shouldFallbackModel = false
                )
            code == 500 || code in 501..599 ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.SERVER_ERROR,
                    httpOrWsCode = code,
                    userMessage = "Gemini internal server error ($code). Retrying…",
                    shouldRetry = true,
                    shouldFallbackModel = false
                )
            code == 400 || code == 1007 ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.BAD_REQUEST,
                    httpOrWsCode = code,
                    userMessage = "Gemini request format rejected ($code): ${msg.take(120)}",
                    shouldRetry = false,
                    shouldFallbackModel = false
                )
            else ->
                GeminiClassifiedError(
                    category = GeminiErrorCategory.TRANSIENT_NETWORK,
                    httpOrWsCode = code,
                    userMessage = msg.ifBlank { "Network interruption ($code)" },
                    shouldRetry = true,
                    shouldFallbackModel = false
                )
        }
    }
}
