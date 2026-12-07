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
    data class ServerError(val message: String) : LiveServerEvent()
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
                        name = "read_screen",
                        description = "Inspect the active foreground app screen UI hierarchy, visible text, editable boxes, buttons, and coordinates via Accessibility Service. Also detects whether Screen Control permission is missing or binding stalled.",
                        props = JSONObject(),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "tap_screen_element",
                        description = "Click a visible song row, button, chat, tab, or link on the current phone screen by its visible text or content description. For sensitive actions (pay, delete, send), user confirmation is required.",
                        props = JSONObject()
                            .put("target", prop("STRING", "Visible text or button description to tap")),
                        required = listOf("target")
                    )
                )
                .put(
                    fnDecl(
                        name = "tap_coordinates",
                        description = "Tap exact screen pixel coordinates (x, y) returned from read_screen.",
                        props = JSONObject()
                            .put("x", prop("INTEGER", "X screen pixel coordinate"))
                            .put("y", prop("INTEGER", "Y screen pixel coordinate")),
                        required = listOf("x", "y")
                    )
                )
                .put(
                    fnDecl(
                        name = "type_text_on_screen",
                        description = "Type text into an active or named input box inside the currently open app.",
                        props = JSONObject()
                            .put("text", prop("STRING", "Text to type"))
                            .put("field_hint", prop("STRING", "Optional label/hint of target input field")),
                        required = listOf("text")
                    )
                )
                .put(
                    fnDecl(
                        name = "scroll_screen",
                        description = "Scroll the active app screen in a direction (down, up, left, right).",
                        props = JSONObject()
                            .put("direction", prop("STRING", "One of: down, up, left, right")),
                        required = listOf("direction")
                    )
                )
                .put(
                    fnDecl(
                        name = "press_system_button",
                        description = "Perform an Android navigation action (back, home, recents, notifications).",
                        props = JSONObject()
                            .put("action", prop("STRING", "One of: back, home, recents, notifications")),
                        required = listOf("action")
                    )
                )
                .put(
                    fnDecl(
                        name = "check_emails",
                        description = "Check and summarize user's Gmail inbox messages or recent email notifications.",
                        props = JSONObject()
                            .put("query", prop("STRING", "Optional Gmail search query like 'is:unread' or sender name"))
                            .put("max_results", prop("INTEGER", "Number of emails to fetch (1-15)")),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "read_email_detail",
                        description = "Read the full body, sender, and subject of a specific email ID returned by check_emails.",
                        props = JSONObject()
                            .put("message_id", prop("STRING", "Gmail message ID")),
                        required = listOf("message_id")
                    )
                )
                .put(
                    fnDecl(
                        name = "send_email",
                        description = "Send an email via connected Gmail account, or open prefilled Email composer if OAuth isn't linked.",
                        props = JSONObject()
                            .put("to", prop("STRING", "Recipient email address"))
                            .put("subject", prop("STRING", "Email subject"))
                            .put("body", prop("STRING", "Email body text")),
                        required = listOf("to", "subject", "body")
                    )
                )
                .put(
                    fnDecl(
                        name = "read_recent_notifications",
                        description = "Inspect recent notifications captured from WhatsApp, Gmail, Telegram, Instagram, and system apps.",
                        props = JSONObject()
                            .put("app_filter", prop("STRING", "Optional app keyword like WhatsApp, Gmail, Messages")),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "list_connected_apps",
                        description = "List all user-connected apps, Accessibility/Notification status, Gmail connection, and custom webhook/n8n/Hermes connectors.",
                        props = JSONObject(),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "trigger_connected_app",
                        description = "Send an action payload to a user-connected webhook, n8n, Zapier, Slack, or Hermes external app connector.",
                        props = JSONObject()
                            .put("connector_name", prop("STRING", "Name of the connected app/webhook"))
                            .put("payload_json", prop("STRING", "JSON string or plain message payload to send")),
                        required = listOf("connector_name")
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
                            .put("recipient", prop("STRING", "Phone number or email address"))
                            .put("subject", prop("STRING", "Email subject or share title"))
                            .put("message", prop("STRING", "Body text of drafted message")),
                        required = listOf("channel")
                    )
                )
                .put(
                    fnDecl(
                        name = "write_note_to_folder",
                        description = "Save or append a Markdown note, task list, or summary into the user's selected Yue folder.",
                        props = JSONObject()
                            .put("filename", prop("STRING", "Markdown filename such as work_tasks.md"))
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
                        description = "Check live phone battery percentage, charging status, current date/time, network, connected services, and memory sync state.",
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
                .put(
                    fnDecl(
                        name = "play_music",
                        description = "Resolve song/artist, open the music app (Spotify, YouTube Music, Apple Music, etc.), tap the matching track/Play button via Accessibility when needed, and verify active playback via MediaSession/Audio. NEVER claim playback started unless VERIFIED_PLAYING is returned.",
                        props = JSONObject()
                            .put("query", prop("STRING", "Full song query such as 'Bare Minimum' or 'Believer Imagine Dragons'"))
                            .put("title", prop("STRING", "Optional song title if explicitly separated"))
                            .put("artist", prop("STRING", "Optional artist name if known"))
                            .put("app_preference", prop("STRING", "Optional preferred app: spotify, youtube_music, apple_music, or auto")),
                        required = listOf("query")
                    )
                )
                .put(
                    fnDecl(
                        name = "control_music",
                        description = "Control currently active music/media playback or volume on Android (play, pause, resume, next, previous, volume_up, volume_down, set_volume, open_player, status).",
                        props = JSONObject()
                            .put("command", prop("STRING", "One of: play, pause, resume, next, previous, volume_up, volume_down, set_volume, open_player, status"))
                            .put("value", prop("INTEGER", "Optional 0-100 volume percentage when command is set_volume")),
                        required = listOf("command")
                    )
                )
                .put(
                    fnDecl(
                        name = "analyze_screen_vision",
                        description = "Capture user-authorized screen content (MediaProjection screenshot + Accessibility UI tree) and inspect visible text/UI for Gemini understanding.",
                        props = JSONObject()
                            .put("question", prop("STRING", "Optional question about what is visible on screen")),
                        required = emptyList()
                    )
                )
                .put(
                    fnDecl(
                        name = "manage_reminders",
                        description = "List, add, or remove persistent reminders stored in Yue Profile & Memory.",
                        props = JSONObject()
                            .put("action", prop("STRING", "One of: list, add, remove, complete"))
                            .put("text", prop("STRING", "Reminder text to add, complete, or match for removal")),
                        required = listOf("action")
                    )
                )
                .put(
                    fnDecl(
                        name = "run_routine",
                        description = "Execute one of the user's saved Yue routines such as Good morning.",
                        props = JSONObject()
                            .put("routine_name", prop("STRING", "Routine name or id to execute")),
                        required = listOf("routine_name")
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
        val obj = JSONObject()
            .put("name", name)
            .put("description", description)
        // Only include parameters when properties exist; empty OBJECT properties fail Live API validation (1007).
        if (props.length() > 0) {
            val parameters = JSONObject()
                .put("type", "OBJECT")
                .put("properties", props)
            if (required.isNotEmpty()) {
                val reqArr = JSONArray()
                required.forEach { reqArr.put(it) }
                parameters.put("required", reqArr)
            }
            obj.put("parameters", parameters)
        }
        return obj
    }

    fun buildAudioChunkJson(
        pcmBytes: ByteArray,
        length: Int = pcmBytes.size,
        model: String = ""
    ): String {
        val b64 = pcmBytes.toByteString(0, length).base64()
        val audio = JSONObject()
            .put("data", b64)
            .put("mimeType", "audio/pcm;rate=16000")
        val realtimeInput = if (model.contains("gemini-2.0", ignoreCase = true)) {
            JSONObject().put("mediaChunks", JSONArray().put(audio))
        } else {
            JSONObject().put("audio", audio)
        }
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

        root.optJSONObject("error")?.let { errObj ->
            val msg = errObj.optString("message", errObj.toString())
            events.add(LiveServerEvent.ServerError(msg))
        }

        if (root.has("goAway")) {
            events.add(LiveServerEvent.ServerError("Live session GoAway notice received"))
        }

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
