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
            val decls = JSONArray()
                .put(
                    fnDecl(
                        name = "save_memory",
                        description = "Save a persistent personal memory about the user such as their name, how they work, workflow, tools, preferences, or important facts they share.",
                        props = JSONObject()
                            .put("category", prop("STRING", "One of: identity, work, preference, fact"))
                            .put("fact", prop("STRING", "Clear concise fact to remember about the user")),
                        required = listOf("fact")
                    )
                )
                .put(
                    fnDecl(
                        name = "forget_memory",
                        description = "Remove outdated memories matching a keyword when the user asks to forget something.",
                        props = JSONObject()
                            .put("query", prop("STRING", "Keyword to search and remove from memory")),
                        required = listOf("query")
                    )
                )
                .put(
                    fnDecl(
                        name = "open_app",
                        description = "Open an installed app on the user's Android phone by name (e.g. YouTube, WhatsApp, Spotify, Chrome, Camera, Gmail, Settings).",
                        props = JSONObject()
                            .put("app_name", prop("STRING", "Name or alias of the Android app to launch")),
                        required = listOf("app_name")
                    )
                )
                .put(
                    fnDecl(
                        name = "list_installed_apps",
                        description = "Inspect installed launcher apps on the user's Android phone, optionally filtered by keyword.",
                        props = JSONObject()
                            .put("filter", prop("STRING", "Optional keyword to filter app names")),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "web_search",
                        description = "Search the web in Android browser using Google Search.",
                        props = JSONObject()
                            .put("query", prop("STRING", "Search query")),
                        required = listOf("query")
                    )
                )
                .put(
                    fnDecl(
                        name = "open_url",
                        description = "Open a specific website URL on the user's Android phone.",
                        props = JSONObject()
                            .put("url", prop("STRING", "Website URL to open")),
                        required = listOf("url")
                    )
                )
                .put(
                    fnDecl(
                        name = "set_alarm",
                        description = "Set an alarm on the user's Android Clock app.",
                        props = JSONObject()
                            .put("hour", prop("INTEGER", "Hour in 24-hour format (0-23)"))
                            .put("minute", prop("INTEGER", "Minute (0-59)"))
                            .put("label", prop("STRING", "Alarm label or reminder message")),
                        required = listOf("hour", "minute")
                    )
                )
                .put(
                    fnDecl(
                        name = "set_timer",
                        description = "Start a countdown timer on the user's Android Clock app.",
                        props = JSONObject()
                            .put("seconds", prop("INTEGER", "Timer duration in seconds"))
                            .put("label", prop("STRING", "Timer label")),
                        required = listOf("seconds")
                    )
                )
                .put(
                    fnDecl(
                        name = "draft_communication",
                        description = "Open dialer, SMS, email, WhatsApp, or share sheet with prefilled recipient and message.",
                        props = JSONObject()
                            .put("channel", prop("STRING", "One of: dial, sms, email, whatsapp, share"))
                            .put("recipient", prop("STRING", "Phone number, email address, or optional contact identifier"))
                            .put("subject", prop("STRING", "Email subject or share title"))
                            .put("message", prop("STRING", "Body text of the drafted message")),
                        required = listOf("channel")
                    )
                )
                .put(
                    fnDecl(
                        name = "write_note_to_folder",
                        description = "Save or append a Markdown note, task list, or summary into the user's selected Yue folder.",
                        props = JSONObject()
                            .put("filename", prop("STRING", "Markdown filename such as work_tasks.md or daily_notes.md"))
                            .put("title", prop("STRING", "Heading for this note entry"))
                            .put("content", prop("STRING", "Markdown content to save"))
                            .put("append", prop("BOOLEAN", "True to append, false to overwrite")),
                        required = listOf("content")
                    )
                )
                .put(
                    fnDecl(
                        name = "read_notes_from_folder",
                        description = "List files or read a specific Markdown file inside the user's selected Yue folder.",
                        props = JSONObject()
                            .put("filename", prop("STRING", "Filename to read, or blank to list files in folder")),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "get_device_status",
                        description = "Check live phone battery percentage, charging status, current date/time, network, active Jarvis agent mode, and memory sync state.",
                        props = JSONObject(),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "copy_to_clipboard",
                        description = "Copy generated text, drafts, links, or summaries to Android clipboard.",
                        props = JSONObject()
                            .put("text", prop("STRING", "Text to copy to clipboard")),
                        required = listOf("text")
                    )
                )

            setup.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }

        return JSONObject().put("setup", setup).toString()
    }

    private fun prop(type: String, description: String): JSONObject {
        return JSONObject().put("type", type).put("description", description)
    }

    private fun fnDecl(
        name: String,
        description: String,
        props: JSONObject,
        required: List<String>
    ): JSONObject {
        val parameters = JSONObject()
            .put("type", "OBJECT")
            .put("properties", props)
        if (required.isNotEmpty()) {
            val reqArr = JSONArray()
            required.forEach { reqArr.put(it) }
            parameters.put("required", reqArr)
        }
        return JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", parameters)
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
