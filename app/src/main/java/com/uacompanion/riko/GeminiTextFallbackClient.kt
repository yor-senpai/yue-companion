package com.uacompanion.riko

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Centralized Gemini REST generateContent client with /v1beta/models discovery,
 * gemini-3.5-flash-lite default + 404 model failover, 400/429/500/503 error handling,
 * full ToolRegistry multi-step function calling, and per-stage latency telemetry.
 */
object GeminiTextFallbackClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .build()

    fun sendTextWithTools(
        apiKey: String,
        systemPrompt: String,
        recentTurns: List<Pair<String, String>>,
        userMessage: String,
        preferredModel: String = GeminiModelCatalog.DEFAULT_TEXT_MODEL,
        enableTools: Boolean = true,
        executeTool: (name: String, args: JSONObject) -> String
    ): Result<String> {
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("Gemini API key missing"))
        }

        val turnStartMs = System.currentTimeMillis()
        return try {
            val contents = buildContentsArray(recentTurns, userMessage)
            val toolsArr = if (enableTools) {
                JSONArray().put(JSONObject().put("functionDeclarations", ToolRegistry.buildFunctionDeclarationsArray()))
            } else {
                null
            }

            val candidates = GeminiModelCatalog.resolveTextModelCandidates(apiKey, preferredModel)
            var modelIdx = 0
            var transientRetries = 0
            var step = 0

            while (step < 6 && modelIdx < candidates.size) {
                val activeModel = candidates[modelIdx].removePrefix("models/")
                val endpoint =
                    "https://generativelanguage.googleapis.com/v1beta/models/$activeModel:generateContent?key=$apiKey"

                val body = JSONObject()
                    .put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    )
                    .put("contents", contents)
                if (toolsArr != null) {
                    body.put("tools", toolsArr)
                }

                val req = Request.Builder()
                    .url(endpoint)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                var httpCode = 0
                var rawErrMsg = ""
                val raw = http.newCall(req).execute().use { resp ->
                    httpCode = resp.code
                    val s = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        rawErrMsg = extractApiErrorMessage(s)
                        null
                    } else {
                        s
                    }
                }

                if (raw == null) {
                    val classified = GeminiModelCatalog.classifyError(httpCode, rawErrMsg)
                    if (classified.shouldFallbackModel && modelIdx + 1 < candidates.size) {
                        modelIdx++
                        continue
                    }
                    if (classified.shouldRetry && transientRetries < 2) {
                        transientRetries++
                        val backoffMs = 800L shl (transientRetries - 1)
                        try {
                            Thread.sleep(backoffMs)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        continue
                    }
                    PipelineMetricsTracker.recordStageLatency("text_api", System.currentTimeMillis() - turnStartMs)
                    return Result.failure(IllegalStateException("Gemini HTTP $httpCode: ${classified.userMessage}"))
                }

                step++
                transientRetries = 0

                val root = JSONObject(raw)
                val candidateContent = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?: return Result.failure(IllegalStateException("Empty Gemini response"))

                contents.put(candidateContent)
                val parts = candidateContent.optJSONArray("parts") ?: JSONArray()

                val functionCalls = mutableListOf<Pair<String, JSONObject>>()
                val textBuilder = StringBuilder()

                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    val fc = p.optJSONObject("functionCall")
                    if (fc != null) {
                        val fnName = fc.optString("name", "")
                        val fnArgs = fc.optJSONObject("args") ?: JSONObject()
                        if (fnName.isNotBlank()) {
                            functionCalls.add(fnName to fnArgs)
                        }
                    }
                    val txt = p.optString("text", "")
                    if (txt.isNotBlank() && !p.optBoolean("thought", false)) {
                        if (textBuilder.isNotEmpty()) textBuilder.append('\n')
                        textBuilder.append(txt)
                    }
                }

                if (functionCalls.isEmpty()) {
                    PipelineMetricsTracker.recordStageLatency("text_api", System.currentTimeMillis() - turnStartMs)
                    return Result.success(textBuilder.toString().trim().ifBlank { "Done." })
                }

                val fnRespParts = JSONArray()
                for ((fnName, fnArgs) in functionCalls) {
                    val toolStartMs = System.currentTimeMillis()
                    val toolOut = executeTool(fnName, fnArgs)
                    PipelineMetricsTracker.recordStageLatency("tool_exec", System.currentTimeMillis() - toolStartMs)
                    fnRespParts.put(
                        JSONObject().put(
                            "functionResponse",
                            JSONObject()
                                .put("name", fnName)
                                .put("response", JSONObject().put("result", toolOut))
                        )
                    )
                }
                contents.put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", fnRespParts)
                )
            }

            PipelineMetricsTracker.recordStageLatency("text_api", System.currentTimeMillis() - turnStartMs)
            Result.success("Completed requested steps.")
        } catch (e: Exception) {
            PipelineMetricsTracker.recordStageLatency("text_api", System.currentTimeMillis() - turnStartMs)
            Result.failure(e)
        }
    }

    /**
     * Generates a single short conversational Gemini response for fast verified local actions
     * so simple intents don't waste an extra function-calling roundtrip.
     */
    fun generateSingleReply(
        apiKey: String,
        systemPrompt: String,
        recentTurns: List<Pair<String, String>>,
        userMessage: String,
        preferredModel: String = GeminiModelCatalog.DEFAULT_TEXT_MODEL
    ): Result<String> {
        return sendTextWithTools(
            apiKey = apiKey,
            systemPrompt = systemPrompt,
            recentTurns = recentTurns,
            userMessage = userMessage,
            preferredModel = preferredModel,
            enableTools = false,
            executeTool = { _, _ -> "" }
        )
    }

    private fun buildContentsArray(recentTurns: List<Pair<String, String>>, userMessage: String): JSONArray {
        val contents = JSONArray()
        for ((u, y) in recentTurns.takeLast(6)) {
            if (u.isNotBlank()) {
                contents.put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", u)))
                )
            }
            if (y.isNotBlank()) {
                contents.put(
                    JSONObject()
                        .put("role", "model")
                        .put("parts", JSONArray().put(JSONObject().put("text", y)))
                )
            }
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userMessage)))
        )
        return contents
    }

    private fun extractApiErrorMessage(raw: String): String {
        return try {
            JSONObject(raw).optJSONObject("error")?.optString("message", raw) ?: raw
        } catch (_: Exception) {
            raw
        }
    }
}
