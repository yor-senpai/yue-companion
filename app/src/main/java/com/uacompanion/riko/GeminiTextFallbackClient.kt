package com.uacompanion.riko

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Reliable Gemini REST generateContent client with full ToolRegistry multi-step function calling.
 * Used for Text Chat turns when a Live Audio WebSocket session isn't running or if a Live model
 * rejects text/audio modality (preventing 1007 CONTENT_TYPE_AUDIO and raw tool-query text leaks).
 */
object GeminiTextFallbackClient {

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .build()

    fun sendTextWithTools(
        apiKey: String,
        systemPrompt: String,
        recentTurns: List<Pair<String, String>>,
        userMessage: String,
        executeTool: (name: String, args: JSONObject) -> String
    ): Result<String> {
        if (apiKey.isBlank()) {
            return Result.failure(IllegalStateException("Gemini API key missing"))
        }

        return try {
            val contents = JSONArray()
            for ((u, y) in recentTurns.takeLast(8)) {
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

            val toolsArr = JSONArray()
                .put(JSONObject().put("functionDeclarations", ToolRegistry.buildFunctionDeclarationsArray()))

            val endpoint =
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"

            repeat(6) {
                val body = JSONObject()
                    .put(
                        "systemInstruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                    )
                    .put("contents", contents)
                    .put("tools", toolsArr)

                val req = Request.Builder()
                    .url(endpoint)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val raw = http.newCall(req).execute().use { resp ->
                    val s = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = try {
                            JSONObject(s).optJSONObject("error")?.optString("message", s) ?: s
                        } catch (_: Exception) {
                            s
                        }
                        return Result.failure(IllegalStateException("Gemini HTTP ${resp.code}: $errMsg"))
                    }
                    s
                }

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
                    if (txt.isNotBlank()) {
                        if (textBuilder.isNotEmpty()) textBuilder.append('\n')
                        textBuilder.append(txt)
                    }
                }

                if (functionCalls.isEmpty()) {
                    return Result.success(textBuilder.toString().trim().ifBlank { "Done." })
                }

                val fnRespParts = JSONArray()
                for ((fnName, fnArgs) in functionCalls) {
                    val toolOut = executeTool(fnName, fnArgs)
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

            Result.success("Completed requested steps.")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
