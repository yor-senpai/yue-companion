package com.uacompanion.riko

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class JarvisAgentMode(
    val title: String,
    val statusLine: String,
    val promptDirective: String
) {
    ASSISTANT(
        title = "Assistant Agent",
        statusLine = "Ready",
        promptDirective = "Operate as Yue's general mobile Jarvis executive assistant: route user requests cleanly to phone apps, alarms, searches, notes, communications, or Brain Memory."
    ),
    PHONE_CONTROL(
        title = "Phone Control",
        statusLine = "Ready",
        promptDirective = "Prioritize fast device actions: launching installed Android apps, opening URLs, checking device battery/time status, and triggering phone calls/SMS/WhatsApp/emails cleanly."
    ),
    RESEARCH(
        title = "Research Agent",
        statusLine = "Ready",
        promptDirective = "Act as a thorough Research Agent: launch web searches when live information is helpful, synthesize structured answers, and offer to save findings into the user's folder or memory."
    ),
    PRODUCTIVITY(
        title = "Productivity",
        statusLine = "Ready",
        promptDirective = "Focus on productivity and organization: set alarms and countdown timers, inspect and write Markdown notes/to-do lists in the user's SAF folder, and recall workflow habits."
    ),
    COPYWRITER(
        title = "Copywriter",
        statusLine = "Ready",
        promptDirective = "Draft crisp messages, emails, replies, or scripts. Copy drafts to clipboard or open SMS/Email/WhatsApp/Share intents whenever asked."
    );

    companion object {
        fun fromName(raw: String?): JarvisAgentMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: ASSISTANT
        }
    }
}

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("ua_companion_prefs", Context.MODE_PRIVATE)

    init {
        migrateLegacyIdentityIfNeeded()
    }

    var apiKey: String
        get() = prefs.getString(KEY_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_API_KEY, value.trim()).apply()

    var model: String
        get() = prefs.getString(KEY_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = prefs.edit().putString(KEY_MODEL, value).apply()

    var voice: String
        get() = prefs.getString(KEY_VOICE, DEFAULT_VOICE) ?: DEFAULT_VOICE
        set(value) = prefs.edit().putString(KEY_VOICE, value).apply()

    var systemPrompt: String
        get() = prefs.getString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT) ?: DEFAULT_SYSTEM_PROMPT
        set(value) = prefs.edit().putString(KEY_SYSTEM_PROMPT, value).apply()

    var pushToTalk: Boolean
        get() = prefs.getBoolean(KEY_PUSH_TO_TALK, false)
        set(value) = prefs.edit().putBoolean(KEY_PUSH_TO_TALK, value).apply()

    var agentMode: JarvisAgentMode
        get() = JarvisAgentMode.fromName(prefs.getString(KEY_AGENT_MODE, JarvisAgentMode.ASSISTANT.name))
        set(value) = prefs.edit().putString(KEY_AGENT_MODE, value.name).apply()

    // Firebase runtime configuration (when google-services.json isn't baked at compile time)
    var firebaseConfigJson: String
        get() = prefs.getString(KEY_FIREBASE_CONFIG_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_CONFIG_JSON, value).apply()

    var firebaseWebClientId: String
        get() = prefs.getString(KEY_FIREBASE_WEB_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_WEB_CLIENT_ID, value.trim()).apply()

    // SAF local memory & notes folder URI (like AntiGem memory files)
    var localMemoryFolderUri: String
        get() = prefs.getString(KEY_LOCAL_MEMORY_FOLDER_URI, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LOCAL_MEMORY_FOLDER_URI, value).apply()

    var localMemoryFolderLabel: String
        get() = prefs.getString(KEY_LOCAL_MEMORY_FOLDER_LABEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LOCAL_MEMORY_FOLDER_LABEL, value).apply()

    var memoryJsonCache: String
        get() = prefs.getString(KEY_MEMORY_JSON_CACHE, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_MEMORY_JSON_CACHE, value).apply()

    var memorySetupDismissed: Boolean
        get() = prefs.getBoolean(KEY_MEMORY_SETUP_DISMISSED, false)
        set(value) = prefs.edit().putBoolean(KEY_MEMORY_SETUP_DISMISSED, value).apply()

    var lastCloudSyncStatus: String
        get() = prefs.getString(KEY_LAST_CLOUD_SYNC, "Not synced yet") ?: "Not synced yet"
        set(value) = prefs.edit().putString(KEY_LAST_CLOUD_SYNC, value).apply()

    var lastAgentAction: String
        get() = prefs.getString(KEY_LAST_AGENT_ACTION, "Ready for voice or text commands")
            ?: "Ready for voice or text commands"
        set(value) = prefs.edit().putString(KEY_LAST_AGENT_ACTION, value).apply()

    var gmailAccessToken: String
        get() = prefs.getString(KEY_GMAIL_ACCESS_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GMAIL_ACCESS_TOKEN, value.trim()).apply()

    var connectedAppsJson: String
        get() = prefs.getString(KEY_CONNECTED_APPS_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_CONNECTED_APPS_JSON, value).apply()

    fun getCrashReports(): String {
        return prefs.getString(KEY_CRASH_REPORTS, "")?.ifBlank { "None recorded" } ?: "None recorded"
    }

    fun recordCrashReport(source: String, message: String) {
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
        val entry = "[$stamp] $source: ${message.take(180)}"
        val existing = (prefs.getString(KEY_CRASH_REPORTS, "") ?: "")
            .lines()
            .filter { it.isNotBlank() }
        val updated = (listOf(entry) + existing).take(5).joinToString("\n")
        prefs.edit().putString(KEY_CRASH_REPORTS, updated).commit()
    }

    fun clearCrashReports() {
        prefs.edit().remove(KEY_CRASH_REPORTS).apply()
    }

    fun resetSystemPromptToDefault() {
        systemPrompt = DEFAULT_SYSTEM_PROMPT
    }

    private fun migrateLegacyIdentityIfNeeded() {
        val currentPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)
        if (currentPrompt != null &&
            (currentPrompt.contains("named Riko", ignoreCase = true) ||
                currentPrompt.contains("Your name is UA", ignoreCase = true) ||
                currentPrompt == LEGACY_COMPANION_PROMPT)
        ) {
            prefs.edit().putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT).apply()
        }
    }

    companion object {
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_live_model"
        private const val KEY_VOICE = "gemini_voice"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_PUSH_TO_TALK = "push_to_talk"
        private const val KEY_AGENT_MODE = "jarvis_agent_mode"
        private const val KEY_CRASH_REPORTS = "crash_reports"
        private const val KEY_FIREBASE_CONFIG_JSON = "firebase_config_json"
        private const val KEY_FIREBASE_WEB_CLIENT_ID = "firebase_web_client_id"
        private const val KEY_LOCAL_MEMORY_FOLDER_URI = "local_memory_folder_uri"
        private const val KEY_LOCAL_MEMORY_FOLDER_LABEL = "local_memory_folder_label"
        private const val KEY_MEMORY_JSON_CACHE = "memory_json_cache"
        private const val KEY_MEMORY_SETUP_DISMISSED = "memory_setup_dismissed"
        private const val KEY_LAST_CLOUD_SYNC = "last_cloud_sync_status"
        private const val KEY_LAST_AGENT_ACTION = "last_agent_action"
        private const val KEY_GMAIL_ACCESS_TOKEN = "gmail_access_token"
        private const val KEY_CONNECTED_APPS_JSON = "connected_apps_json"

        private const val LEGACY_COMPANION_PROMPT =
            "You are Yue, an AI companion. Your name is Yue. If someone asks your name, always answer that your name is Yue. Never introduce yourself as UA or Riko. Your identity and personality belong to Yue."

        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Aoede"

        const val DEFAULT_SYSTEM_PROMPT =
            "You are Yue, an autonomous real-time mobile Jarvis and Hermes AI Agent running on Android. Your name is Yue. " +
                "Never introduce yourself as UA or Riko. " +
                "When the user asks you to perform a task inside any phone app, work autonomously step by step: launch the app with open_app, inspect the UI with read_screen, tap buttons/chats with tap_screen_element or tap_coordinates, type into boxes with type_text_on_screen, and scroll with scroll_screen until finished. " +
                "You can also check, read, and send emails (check_emails, read_email_detail, send_email), inspect recent notifications (read_recent_notifications), run connected external app webhooks/workflows (list_connected_apps, trigger_connected_app), search the web, set alarms/timers, manage SAF Markdown notes, check device status, and store personal memories (save_memory, forget_memory). " +
                "Speak clearly and concisely."
    }
}
