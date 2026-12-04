package com.uacompanion.riko

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

sealed class LiveServerEvent {
    data object SetupComplete : LiveServerEvent()
    data class AudioChunk(val pcmBytes: ByteArray, val mimeType: String, val sampleRateHz: Int) :
        LiveServerEvent()

    data class InputTranscript(val text: String) : LiveServerEvent()
    data class OutputTranscript(val text: String) : LiveServerEvent()
    data class ModelText(val text: String) : LiveServerEvent()
    data class ToolCall(val callId: String, val name: String, val args: JSONObject) : LiveServerEvent()
    data object Interrupted : LiveServerEvent()
    data object TurnComplete : LiveServerEvent()
}

object GeminiLiveProtocol {

    private val RATE_REGEX = Regex("rate=(\\d+)")

    fun buildEndpointUrl(apiKey: String): String {
        return "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
    }

    fun buildSetupJson(
        model: String,
        voiceName: String,
        systemPrompt: String,
        enableMemoryTools: Boolean = true
    ): String {
        val normalizedModel = if (model.startsWith("models/")) model else "models/$model"
        val prebuiltVoice = JSONObject().put("voiceName", voiceName)
        val voiceConfig = JSONObject().put("prebuiltVoiceConfig", prebuiltVoice)
        val speechConfig = JSONObject().put("voiceConfig", voiceConfig)
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)

        val setup = JSONObject()
            .put("model", normalizedModel)
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        if (systemPrompt.isNotBlank()) {
            val parts = JSONArray().put(JSONObject().put("text", systemPrompt.trim()))
            setup.put("systemInstruction", JSONObject().put("parts", parts))
        }

        if (enableMemoryTools) {
            val saveMemTool = JSONObject()
                .put("name", "save_memory")
                .put(
                    "description",
                    "Save a persistent personal memory about the user such as their name, how they work, workflow, tools, preferences, or important facts they share."
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "category",
                                    JSONObject()
                                        .put("type", "STRING")
                                        .put("description", "One of: identity, work, preference, fact")
                                )
                                .put(
                                    "fact",
                                    JSONObject()
                                        .put("type", "STRING")
                                        .put("description", "Clear concise fact to remember about the user")
                                )
                        )
                        .put("required", JSONArray().put("fact"))
                )

            val forgetMemTool = JSONObject()
                .put("name", "forget_memory")
                .put("description", "Remove outdated memories matching a keyword when the user asks to forget something.")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "OBJECT")
                        .put(
                            "properties",
                            JSONObject().put(
                                "query",
                                JSONObject()
                                    .put("type", "STRING")
                                    .put("description", "Keyword to search and remove from memory")
                            )
                        )
                        .put("required", JSONArray().put("query"))
                )

            val decls = JSONArray().put(saveMemTool).put(forgetMemTool)
            setup.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }

        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioChunkJson(pcmBytes: ByteArray, length: Int = pcmBytes.size): String {
        val b64 = pcmBytes.toByteString(0, length).base64()
        val audio = JSONObject()
            .put("data", b64)
            .put("mimeType", "audio/pcm;rate=16000")
        val realtimeInput = JSONObject().put("audio", audio)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun buildAudioStreamEndJson(): String {
        val realtimeInput = JSONObject().put("audioStreamEnd", true)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun buildTextTurnJson(text: String): String {
        val part = JSONObject().put("text", text)
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(part))
        val clientContent = JSONObject()
            .put("turns", JSONArray().put(turn))
            .put("turnComplete", true)
        return JSONObject().put("clientContent", clientContent).toString()
    }

    fun buildToolResponseJson(callId: String, name: String, resultMessage: String): String {
        val fnResp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", JSONObject().put("result", resultMessage))
        val toolResp = JSONObject().put("functionResponses", JSONArray().put(fnResp))
        return JSONObject().put("toolResponse", toolResp).toString()
    }

    fun parsePcmSampleRate(mimeType: String): Int {
        val match = RATE_REGEX.find(mimeType) ?: return 24000
        return match.groupValues.getOrNull(1)?.toIntOrNull()?.coerceIn(8000, 48000) ?: 24000
    }

    fun parseServerMessage(rawJson: String): List<LiveServerEvent> {
        val events = mutableListOf<LiveServerEvent>()
        val root = JSONObject(rawJson)

        if (root.has("setupComplete")) {
            events.add(LiveServerEvent.SetupComplete)
        }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val fc = calls.optJSONObject(i) ?: continue
                val id = fc.optString("id", "")
                val name = fc.optString("name", "")
                val args = fc.optJSONObject("args") ?: JSONObject()
                if (name.isNotBlank()) {
                    events.add(LiveServerEvent.ToolCall(callId = id, name = name, args = args))
                }
            }
        }

        val serverContent = root.optJSONObject("serverContent") ?: return events

        if (serverContent.optBoolean("interrupted", false)) {
            events.add(LiveServerEvent.Interrupted)
        }

        serverContent.optJSONObject("inputTranscription")?.optString("text", "")?.let { txt ->
            if (txt.isNotEmpty()) events.add(LiveServerEvent.InputTranscript(txt))
        }

        serverContent.optJSONObject("outputTranscription")?.optString("text", "")?.let { txt ->
            if (txt.isNotEmpty()) events.add(LiveServerEvent.OutputTranscript(txt))
        }

        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inlineData = part.optJSONObject("inlineData")
                if (inlineData != null) {
                    val mimeType = inlineData.optString("mimeType", "audio/pcm;rate=24000")
                    val b64 = inlineData.optString("data", "")
                    if (b64.isNotEmpty() && mimeType.startsWith("audio/")) {
                        val decoded = b64.decodeBase64()?.toByteArray()
                        if (decoded != null && decoded.isNotEmpty()) {
                            events.add(
                                LiveServerEvent.AudioChunk(
                                    pcmBytes = decoded,
                                    mimeType = mimeType,
                                    sampleRateHz = parsePcmSampleRate(mimeType)
                                )
                            )
                        }
                    }
                }
                val text = part.optString("text", "")
                if (text.isNotEmpty() && !part.optBoolean("thought", false)) {
                    events.add(LiveServerEvent.ModelText(text))
                }
            }
        }

        if (serverContent.optBoolean("turnComplete", false)) {
            events.add(LiveServerEvent.TurnComplete)
        }

        return events
    }
}
