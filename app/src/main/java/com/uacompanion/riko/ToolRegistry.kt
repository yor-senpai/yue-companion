package com.uacompanion.riko

import org.json.JSONArray
import org.json.JSONObject

data class ToolDefinition(
    val name: String,
    val description: String,
    val requiredParams: List<String> = emptyList(),
    val sensitive: Boolean = false
)

/**
 * Canonical Tool Registry with structured schemas & argument validation shared by
 * Gemini Live WebSocket Voice and Gemini Text Chat REST fallback.
 */
object ToolRegistry {

    val DEFINITIONS: List<ToolDefinition> = listOf(
        ToolDefinition("save_memory", "Save personal facts, relationships, preferences, or workflow.", listOf("fact")),
        ToolDefinition("forget_memory", "Forget stored memories matching a query.", listOf("query")),
        ToolDefinition("open_app", "Open an installed Android app and verify it foregrounded.", listOf("app_name")),
        ToolDefinition("check_app_status", "Verify whether an app is foregrounded, installed, or playing media.", emptyList()),
        ToolDefinition("search_screen", "Search inside the active foreground app (e.g., YouTube/Spotify/WhatsApp search bar).", listOf("query")),
        ToolDefinition("read_screen", "Inspect live UI elements, text, and clickable bounds via Accessibility.", emptyList()),
        ToolDefinition("capture_screen_context", "Capture screen vision OCR + Accessibility UI context.", emptyList()),
        ToolDefinition("tap_element", "Tap a visible button, video, song, chat, or link by label.", listOf("target")),
        ToolDefinition("tap_coordinates", "Tap exact screen pixel coordinates (x, y).", listOf("x", "y")),
        ToolDefinition("type_text", "Type text into a focused or named input field.", listOf("text")),
        ToolDefinition("scroll_screen", "Scroll the active screen (down, up, left, right).", listOf("direction")),
        ToolDefinition("press_back", "Press Android Back, Home, Recents, or Notifications.", emptyList()),
        ToolDefinition("play_music", "Open target music/video app (e.g., YouTube, Spotify), search & tap track, and verify real playback.", listOf("query")),
        ToolDefinition("play_next_result", "Switch to the next matching song/video result when the user dislikes the current one ('dusra lagao').", emptyList()),
        ToolDefinition("media_play", "Resume or start active media playback.", emptyList()),
        ToolDefinition("media_pause", "Pause active media playback.", emptyList()),
        ToolDefinition("media_next", "Skip to the next media track or next result.", emptyList()),
        ToolDefinition("media_previous", "Return to the previous media track.", emptyList()),
        ToolDefinition("control_music", "Control volume or player state (volume_up, volume_down, set_volume, open_player, status).", listOf("command")),
        ToolDefinition("retry_last_command", "Inspect and retry the most recent command when the user says 'abhi nahi khula' or 'try again'.", emptyList()),
        ToolDefinition("list_installed_apps", "List installed Android launcher apps.", emptyList()),
        ToolDefinition("check_emails", "Check user's Gmail inbox or recent email notifications.", emptyList()),
        ToolDefinition("read_email_detail", "Read full body of an email by ID.", listOf("message_id")),
        ToolDefinition("send_email", "Send an email via Gmail (requires user confirmation).", listOf("to", "subject", "body"), sensitive = true),
        ToolDefinition("read_recent_notifications", "Read recent WhatsApp, Gmail, SMS, or app alerts.", emptyList()),
        ToolDefinition("list_connected_apps", "List connected services, permissions, and webhooks.", emptyList()),
        ToolDefinition("trigger_connected_app", "Trigger a connected webhook/Hermes/n8n workflow.", listOf("connector_name")),
        ToolDefinition("web_search", "Open Google Search in Android browser.", listOf("query")),
        ToolDefinition("open_url", "Open a website URL in browser.", listOf("url")),
        ToolDefinition("set_alarm", "Set an Android Clock alarm.", listOf("hour", "minute")),
        ToolDefinition("set_timer", "Start an Android Clock timer.", listOf("seconds")),
        ToolDefinition("draft_communication", "Draft a call, SMS, email, WhatsApp, or share message.", listOf("channel")),
        ToolDefinition("manage_reminders", "List, add, complete, or remove reminders.", listOf("action")),
        ToolDefinition("run_routine", "Run a saved Yue routine.", listOf("routine_name")),
        ToolDefinition("write_note_to_folder", "Save or append a Markdown note to the selected folder.", listOf("content")),
        ToolDefinition("read_notes_from_folder", "List or read Markdown notes from the selected folder.", emptyList()),
        ToolDefinition("search_files", "Search accessible files across SAF folder, Downloads, Documents, and Yue notes.", listOf("query")),
        ToolDefinition("list_files", "List accessible files in a folder or Downloads/Yue workspace.", emptyList()),
        ToolDefinition("rename_file", "Rename a writable file and verify the result.", listOf("target_name", "new_name")),
        ToolDefinition("move_file", "Move a writable file to a subfolder inside SAF or Yue workspace.", listOf("target_name", "destination_folder")),
        ToolDefinition("delete_file", "Delete a selected file ONLY after explicit user confirmation showing filename.", listOf("target_name"), sensitive = true),
        ToolDefinition("get_device_status", "Check battery, connectivity, time, and permissions status.", emptyList()),
        ToolDefinition("copy_to_clipboard", "Copy text to Android clipboard.", listOf("text"))
    )

    private val ALIAS_TO_CANONICAL = mapOf(
        "tap_screen_element" to "tap_element",
        "type_text_on_screen" to "type_text",
        "press_system_button" to "press_back",
        "analyze_screen_vision" to "capture_screen_context"
    )

    fun canonicalName(rawName: String): String {
        val clean = rawName.trim()
        return ALIAS_TO_CANONICAL[clean] ?: clean
    }

    fun validateArgs(rawName: String, args: JSONObject): Pair<Boolean, String?> {
        val name = canonicalName(rawName)
        val def = DEFINITIONS.firstOrNull { it.name == name }
            ?: return true to null // Allow fallback execution to report unknown tool consistently

        for (req in def.requiredParams) {
            if (!args.has(req)) {
                return false to "Missing required parameter '$req' for $name"
            }
            val value = args.opt(req)
            if (value is String && value.isBlank()) {
                return false to "Parameter '$req' for $name must not be blank"
            }
        }
        return true to null
    }

    fun buildFunctionDeclarationsArray(): JSONArray {
        return JSONArray()
            .put(
                fnDecl(
                    "save_memory",
                    "Save a persistent personal memory about the user such as their name, girlfriend/partner, friends, family, feelings, work, preferences, or ongoing story.",
                    JSONObject()
                        .put("category", prop("STRING", "One of: identity, relationship, work, preference, fact"))
                        .put("fact", prop("STRING", "Clear concise fact to remember permanently")),
                    listOf("fact")
                )
            )
            .put(
                fnDecl(
                    "forget_memory",
                    "Remove outdated memories matching a keyword when asked to forget something.",
                    JSONObject().put("query", prop("STRING", "Keyword to search and remove")),
                    listOf("query")
                )
            )
            .put(
                fnDecl(
                    "open_app",
                    "Open an installed app on the user's Android phone by name (YouTube, Spotify, WhatsApp, Chrome, Gmail, Settings) and verify whether it foregrounded.",
                    JSONObject().put("app_name", prop("STRING", "Name or alias of the Android app to launch")),
                    listOf("app_name")
                )
            )
            .put(
                fnDecl(
                    "check_app_status",
                    "Verify which app is currently foregrounded on screen, whether a requested app opened, and current media playback state.",
                    JSONObject().put("app_name", prop("STRING", "Optional app name to verify against foreground")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "search_screen",
                    "Search inside the currently active foreground app (opens Search bar if visible, types query, and submits).",
                    JSONObject().put("query", prop("STRING", "Search query to type into the active app")),
                    listOf("query")
                )
            )
            .put(
                fnDecl(
                    "read_screen",
                    "Inspect the active foreground app screen UI hierarchy, visible text, editable boxes, buttons, and coordinates via Accessibility Service.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "capture_screen_context",
                    "Capture user-authorized screen content (MediaProjection screenshot OCR + Accessibility UI tree) and inspect what is visible on screen.",
                    JSONObject().put("question", prop("STRING", "Optional question about what is visible on screen")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "tap_element",
                    "Tap a visible song row, video, button, chat, tab, or link on screen by its visible text or description.",
                    JSONObject().put("target", prop("STRING", "Visible text or button description to tap")),
                    listOf("target")
                )
            )
            .put(
                fnDecl(
                    "tap_coordinates",
                    "Tap exact screen pixel coordinates (x, y) returned from read_screen.",
                    JSONObject()
                        .put("x", prop("INTEGER", "X screen pixel coordinate"))
                        .put("y", prop("INTEGER", "Y screen pixel coordinate")),
                    listOf("x", "y")
                )
            )
            .put(
                fnDecl(
                    "type_text",
                    "Type text into an active or named input field inside the currently open app.",
                    JSONObject()
                        .put("text", prop("STRING", "Text to type"))
                        .put("field_hint", prop("STRING", "Optional label/hint of target input field")),
                    listOf("text")
                )
            )
            .put(
                fnDecl(
                    "scroll_screen",
                    "Scroll the active app screen in a direction (down, up, left, right).",
                    JSONObject().put("direction", prop("STRING", "One of: down, up, left, right")),
                    listOf("direction")
                )
            )
            .put(
                fnDecl(
                    "press_back",
                    "Perform Android navigation action (defaults to back; also supports home, recents, notifications).",
                    JSONObject().put("action", prop("STRING", "Optional: back, home, recents, notifications")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "play_music",
                    "Open the requested app (YouTube, Spotify, YouTube Music, etc.), search for the song/video, tap a matching result via Accessibility, and verify active playback. ONLY claim it is playing if VERIFIED_PLAYING is returned.",
                    JSONObject()
                        .put("query", prop("STRING", "Song/video query such as 'Criminal song' or 'Believer'"))
                        .put("title", prop("STRING", "Optional song title"))
                        .put("artist", prop("STRING", "Optional artist name"))
                        .put("app_preference", prop("STRING", "Target app: youtube, spotify, youtube_music, or auto")),
                    listOf("query")
                )
            )
            .put(
                fnDecl(
                    "play_next_result",
                    "Switch to the next song/video result when the user says they do not like the current track ('ye accha nahi lag raha, dusra lagao') or want another version.",
                    JSONObject().put("new_query", prop("STRING", "Optional refined query; leave blank to pick the next result for the previous search")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "media_play",
                    "Resume or start current media playback.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "media_pause",
                    "Pause current media playback.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "media_next",
                    "Skip to the next media track or next result.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "media_previous",
                    "Return to the previous media track.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "control_music",
                    "Control volume or media status (volume_up, volume_down, set_volume, open_player, status, play, pause, next, previous).",
                    JSONObject()
                        .put("command", prop("STRING", "One of: status, play, pause, next, previous, volume_up, volume_down, set_volume, open_player"))
                        .put("value", prop("INTEGER", "Optional 0-100 volume percentage for set_volume")),
                    listOf("command")
                )
            )
            .put(
                fnDecl(
                    "retry_last_command",
                    "Inspect screen state and retry the last attempted command when the user says 'abhi nahi khula', 'didn't open', or 'try again'.",
                    JSONObject().put("reason", prop("STRING", "Optional user feedback such as 'abhi nahi khula'")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "list_installed_apps",
                    "Inspect installed launcher apps on the phone, optionally filtered by keyword.",
                    JSONObject().put("filter", prop("STRING", "Optional filter keyword")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "check_emails",
                    "Check and summarize user's Gmail inbox messages or recent email notifications.",
                    JSONObject()
                        .put("query", prop("STRING", "Optional Gmail query"))
                        .put("max_results", prop("INTEGER", "Max emails (1-15)")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "read_email_detail",
                    "Read full body, sender, and subject of a specific email ID returned by check_emails.",
                    JSONObject().put("message_id", prop("STRING", "Gmail message ID")),
                    listOf("message_id")
                )
            )
            .put(
                fnDecl(
                    "send_email",
                    "Send an email via connected Gmail account or open prefilled composer (requires confirmation).",
                    JSONObject()
                        .put("to", prop("STRING", "Recipient email"))
                        .put("subject", prop("STRING", "Subject"))
                        .put("body", prop("STRING", "Email body")),
                    listOf("to", "subject", "body")
                )
            )
            .put(
                fnDecl(
                    "read_recent_notifications",
                    "Inspect recent notifications captured from WhatsApp, Gmail, Telegram, Instagram, and system apps.",
                    JSONObject().put("app_filter", prop("STRING", "Optional app keyword")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "list_connected_apps",
                    "List user-connected apps, Accessibility/Notification status, Gmail connection, and custom webhook connectors.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "trigger_connected_app",
                    "Send an action payload to a connected webhook, n8n, Zapier, Slack, or custom connector.",
                    JSONObject()
                        .put("connector_name", prop("STRING", "Connected app name"))
                        .put("payload_json", prop("STRING", "JSON payload or message")),
                    listOf("connector_name")
                )
            )
            .put(
                fnDecl(
                    "web_search",
                    "Search the web in Android browser using Google Search.",
                    JSONObject().put("query", prop("STRING", "Search query")),
                    listOf("query")
                )
            )
            .put(
                fnDecl(
                    "open_url",
                    "Open a specific website URL on the user's phone.",
                    JSONObject().put("url", prop("STRING", "Website URL")),
                    listOf("url")
                )
            )
            .put(
                fnDecl(
                    "set_alarm",
                    "Set an alarm on Android Clock.",
                    JSONObject()
                        .put("hour", prop("INTEGER", "Hour 0-23"))
                        .put("minute", prop("INTEGER", "Minute 0-59"))
                        .put("label", prop("STRING", "Alarm label")),
                    listOf("hour", "minute")
                )
            )
            .put(
                fnDecl(
                    "set_timer",
                    "Start a countdown timer on Android Clock.",
                    JSONObject()
                        .put("seconds", prop("INTEGER", "Duration in seconds"))
                        .put("label", prop("STRING", "Timer label")),
                    listOf("seconds")
                )
            )
            .put(
                fnDecl(
                    "draft_communication",
                    "Open dialer, SMS, email, WhatsApp, or share sheet with prefilled recipient and message.",
                    JSONObject()
                        .put("channel", prop("STRING", "One of: dial, sms, email, whatsapp, share"))
                        .put("recipient", prop("STRING", "Phone number or email"))
                        .put("subject", prop("STRING", "Email subject or title"))
                        .put("message", prop("STRING", "Drafted body text")),
                    listOf("channel")
                )
            )
            .put(
                fnDecl(
                    "manage_reminders",
                    "List, add, complete, or remove persistent reminders.",
                    JSONObject()
                        .put("action", prop("STRING", "One of: list, add, remove, complete"))
                        .put("text", prop("STRING", "Reminder text")),
                    listOf("action")
                )
            )
            .put(
                fnDecl(
                    "run_routine",
                    "Execute one of the user's saved Yue routines.",
                    JSONObject().put("routine_name", prop("STRING", "Routine name or ID")),
                    listOf("routine_name")
                )
            )
            .put(
                fnDecl(
                    "write_note_to_folder",
                    "Save or append a Markdown note into the user's selected Yue folder.",
                    JSONObject()
                        .put("filename", prop("STRING", "Markdown filename"))
                        .put("title", prop("STRING", "Heading"))
                        .put("content", prop("STRING", "Markdown content"))
                        .put("append", prop("BOOLEAN", "True to append")),
                    listOf("content")
                )
            )
            .put(
                fnDecl(
                    "read_notes_from_folder",
                    "List files or read a Markdown note inside the user's selected Yue folder.",
                    JSONObject().put("filename", prop("STRING", "Optional filename to read")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "search_files",
                    "Search user-accessible files in linked SAF folder, Yue workspace, and MediaStore Downloads/Documents.",
                    JSONObject()
                        .put("query", prop("STRING", "Filename keyword to search for"))
                        .put("directory_hint", prop("STRING", "Optional folder filter like Downloads or Notes")),
                    listOf("query")
                )
            )
            .put(
                fnDecl(
                    "list_files",
                    "List user-accessible files in the linked SAF folder, Downloads, or Yue workspace.",
                    JSONObject().put("directory_hint", prop("STRING", "Optional folder filter")),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "rename_file",
                    "Rename a writable file in the linked SAF folder or Yue workspace and verify.",
                    JSONObject()
                        .put("target_name", prop("STRING", "Current filename"))
                        .put("new_name", prop("STRING", "New filename")),
                    listOf("target_name", "new_name")
                )
            )
            .put(
                fnDecl(
                    "move_file",
                    "Move a writable file into a subfolder in the linked SAF folder or Yue workspace.",
                    JSONObject()
                        .put("target_name", prop("STRING", "Filename to move"))
                        .put("destination_folder", prop("STRING", "Destination subfolder name")),
                    listOf("target_name", "destination_folder")
                )
            )
            .put(
                fnDecl(
                    "delete_file",
                    "Delete a specific file ONLY after showing its exact name and getting explicit user confirmation.",
                    JSONObject().put("target_name", prop("STRING", "Exact filename to delete")),
                    listOf("target_name")
                )
            )
            .put(
                fnDecl(
                    "get_device_status",
                    "Check live battery, charging, date/time, network, permissions, and memory state.",
                    JSONObject(),
                    emptyList()
                )
            )
            .put(
                fnDecl(
                    "copy_to_clipboard",
                    "Copy text to Android clipboard.",
                    JSONObject().put("text", prop("STRING", "Text to copy")),
                    listOf("text")
                )
            )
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
}
