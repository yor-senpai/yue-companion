package com.uacompanion.riko

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class YueThemePreset(
    val key: String,
    val label: String,
    val isLight: Boolean,
    val bgTopColor: Int,
    val bgSecondaryColor: Int,
    val bgGlowColor: Int,
    val surfaceColor: Int,
    val cardColor: Int,
    val textPrimaryColor: Int,
    val textSecondaryColor: Int,
    val textMutedColor: Int,
    val orbCoreLight: Int,
    val orbCoreMid: Int,
    val orbCoreDeep: Int,
    val accentColor: Int,
    val accentBlueViolet: Int
) {
    MIDNIGHT(
        key = "MIDNIGHT",
        label = "Midnight",
        isLight = false,
        bgTopColor = 0xFF080611.toInt(),
        bgSecondaryColor = 0xFF100B20.toInt(),
        bgGlowColor = 0xFF251044.toInt(),
        surfaceColor = 0xCC120D24.toInt(),
        cardColor = 0xE0130E26.toInt(),
        textPrimaryColor = 0xFFF5F0FF.toInt(),
        textSecondaryColor = 0xFFA9A0BA.toInt(),
        textMutedColor = 0xFF726887.toInt(),
        orbCoreLight = 0xFFC4A5FF.toInt(),
        orbCoreMid = 0xFF8B5CF6.toInt(),
        orbCoreDeep = 0xFF251044.toInt(),
        accentColor = 0xFFA855F7.toInt(),
        accentBlueViolet = 0xFF6554FF.toInt()
    ),
    OBSIDIAN(
        key = "OBSIDIAN",
        label = "Obsidian",
        isLight = false,
        bgTopColor = 0xFF06050B.toInt(),
        bgSecondaryColor = 0xFF0C0A16.toInt(),
        bgGlowColor = 0xFF1E0D36.toInt(),
        surfaceColor = 0xDB0E0B1A.toInt(),
        cardColor = 0xEB0F0C1C.toInt(),
        textPrimaryColor = 0xFFF5F0FF.toInt(),
        textSecondaryColor = 0xFF9C93AE.toInt(),
        textMutedColor = 0xFF655C78.toInt(),
        orbCoreLight = 0xFFC4A5FF.toInt(),
        orbCoreMid = 0xFF8B5CF6.toInt(),
        orbCoreDeep = 0xFF1E0D36.toInt(),
        accentColor = 0xFFA855F7.toInt(),
        accentBlueViolet = 0xFF6554FF.toInt()
    ),
    DUSK(
        key = "DUSK",
        label = "Soft Dusk",
        isLight = true,
        bgTopColor = 0xFFF6F3FC.toInt(),
        bgSecondaryColor = 0xFFFFFFFF.toInt(),
        bgGlowColor = 0xFFEAE2FA.toInt(),
        surfaceColor = 0xEBFFFFFF.toInt(),
        cardColor = 0xFFFFFFFF.toInt(),
        textPrimaryColor = 0xFF171026.toInt(),
        textSecondaryColor = 0xFF5E5275.toInt(),
        textMutedColor = 0xFF8B7FA3.toInt(),
        orbCoreLight = 0xFFC4A5FF.toInt(),
        orbCoreMid = 0xFF8B5CF6.toInt(),
        orbCoreDeep = 0xFF3D1E73.toInt(),
        accentColor = 0xFF8B5CF6.toInt(),
        accentBlueViolet = 0xFF6554FF.toInt()
    );

    companion object {
        fun fromKey(raw: String?): YueThemePreset {
            return entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: MIDNIGHT
        }
    }
}

enum class JarvisAgentMode(
    val title: String,
    val statusLine: String,
    val promptDirective: String
) {
    ASSISTANT(
        title = "Assistant Agent",
        statusLine = "Ready",
        promptDirective = "Operate as Yue's general mobile AI companion & phone agent: handle music search-to-playback verification, Accessibility UI control, screen reading, alarms, web search, notes, emails, and Memory cleanly using feminine Hinglish (Roman script) for Hindi/Hinglish or English for English."
    ),
    PHONE_CONTROL(
        title = "Phone Control",
        statusLine = "Ready",
        promptDirective = "Prioritize reliable multi-step Android control: open_app, read_screen/analyze_screen_vision, tap/type/scroll, verify results on screen before confirming completion, and always ask before sensitive sends/deletes/payments."
    ),
    RESEARCH(
        title = "Research Agent",
        statusLine = "Ready",
        promptDirective = "Act as a sharp Research Agent: launch web searches when live information helps, give direct honest analysis, and offer to save notes into memory using Yue's close-friend feminine voice."
    ),
    PRODUCTIVITY(
        title = "Productivity",
        statusLine = "Ready",
        promptDirective = "Focus on productivity: manage reminders, routines, alarms, timers, and Markdown notes in the user's folder cleanly."
    ),
    COPYWRITER(
        title = "Copywriter",
        statusLine = "Ready",
        promptDirective = "Draft crisp messages, emails, replies, or scripts, and copy drafts or open SMS/Email/WhatsApp/Share composers cleanly."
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
        set(value) = prefs.edit()
            .putString(KEY_VOICE, value)
            .putBoolean(KEY_V1_VOICE_MIGRATED, true)
            .apply()

    var systemPrompt: String
        get() = prefs.getString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT) ?: DEFAULT_SYSTEM_PROMPT
        set(value) = prefs.edit().putString(KEY_SYSTEM_PROMPT, value).apply()

    // Kept for legacy compatibility; Live Session never behaves as push-to-talk
    var pushToTalk: Boolean
        get() = prefs.getBoolean(KEY_PUSH_TO_TALK, false)
        set(value) = prefs.edit().putBoolean(KEY_PUSH_TO_TALK, value).apply()

    var v1MinimalVoiceMode: Boolean
        get() = prefs.getBoolean(KEY_V1_MINIMAL_VOICE_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_V1_MINIMAL_VOICE_MODE, value).apply()

    var agentMode: JarvisAgentMode
        get() = JarvisAgentMode.fromName(prefs.getString(KEY_AGENT_MODE, JarvisAgentMode.ASSISTANT.name))
        set(value) = prefs.edit().putString(KEY_AGENT_MODE, value.name).apply()

    // Profile & Personalization
    var firstName: String
        get() = prefs.getString(KEY_FIRST_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIRST_NAME, value.trim()).apply()

    var lastName: String
        get() = prefs.getString(KEY_LAST_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_NAME, value.trim()).apply()

    var profilePhotoPath: String
        get() = prefs.getString(KEY_PROFILE_PHOTO_PATH, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PROFILE_PHOTO_PATH, value).apply()

    var alwaysRememberedMemory: String
        get() = prefs.getString(KEY_ALWAYS_REMEMBERED, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ALWAYS_REMEMBERED, value.trim()).apply()

    var remindersJson: String
        get() = prefs.getString(KEY_REMINDERS_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_REMINDERS_JSON, value).apply()

    var routinesJson: String
        get() = prefs.getString(KEY_ROUTINES_JSON, DEFAULT_ROUTINES_JSON) ?: DEFAULT_ROUTINES_JSON
        set(value) = prefs.edit().putString(KEY_ROUTINES_JSON, value).apply()

    // Yue 2.0 Purple Appearance & Settings Toggles
    var themePreset: YueThemePreset
        get() = YueThemePreset.fromKey(prefs.getString(KEY_THEME_PRESET, YueThemePreset.MIDNIGHT.key))
        set(value) = prefs.edit().putString(KEY_THEME_PRESET, value.key).apply()

    var orbProfile: String
        get() = prefs.getString(KEY_ORB_PROFILE, "balanced") ?: "balanced"
        set(value) = prefs.edit().putString(KEY_ORB_PROFILE, value.lowercase(Locale.US)).apply()

    var reducedMotion: Boolean
        get() = prefs.getBoolean(KEY_REDUCED_MOTION, false)
        set(value) = prefs.edit().putBoolean(KEY_REDUCED_MOTION, value).apply()

    var autoSpeak: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SPEAK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SPEAK, value).apply()

    var homeVrmMode: Boolean
        get() = prefs.getBoolean(KEY_HOME_VRM_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_HOME_VRM_MODE, value).apply()

    var screenReadingEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_READING, false)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_READING, value).apply()

    var screenControlEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_CONTROL, false)
        set(value) = prefs.edit().putBoolean(KEY_SCREEN_CONTROL, value).apply()

    var heyYueEnabled: Boolean
        get() = prefs.getBoolean(KEY_HEY_YUE, false)
        set(value) = prefs.edit().putBoolean(KEY_HEY_YUE, value).apply()

    var bubbleOnHeyYue: Boolean
        get() = prefs.getBoolean(KEY_BUBBLE_ON_HEY_YUE, true)
        set(value) = prefs.edit().putBoolean(KEY_BUBBLE_ON_HEY_YUE, value).apply()

    var callAssistantEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_ASSISTANT, false)
        set(value) = prefs.edit().putBoolean(KEY_CALL_ASSISTANT, value).apply()

    var requireSensitiveConfirmation: Boolean
        get() = prefs.getBoolean(KEY_SENSITIVE_CONFIRM, true)
        set(value) = prefs.edit().putBoolean(KEY_SENSITIVE_CONFIRM, value).apply()

    // Modular VRM Settings
    var vrmEnabled: Boolean
        get() = prefs.getBoolean(KEY_VRM_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_VRM_ENABLED, value).apply()

    var vrmQuality: VrmQuality
        get() = VrmQuality.fromName(prefs.getString(KEY_VRM_QUALITY, VrmQuality.AUTOMATIC.name))
        set(value) = prefs.edit().putString(KEY_VRM_QUALITY, value.name).apply()

    var useCustomVrm: Boolean
        get() = prefs.getBoolean(KEY_USE_CUSTOM_VRM, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_CUSTOM_VRM, value).apply()

    var customVrmName: String
        get() = prefs.getString(KEY_CUSTOM_VRM_NAME, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_VRM_NAME, value).apply()

    var galleryJson: String
        get() = prefs.getString(KEY_GALLERY_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_GALLERY_JSON, value).apply()

    // Firebase & External Backend configuration
    var firebaseConfigJson: String
        get() = prefs.getString(KEY_FIREBASE_CONFIG_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_CONFIG_JSON, value).apply()

    var firebaseWebClientId: String
        get() = prefs.getString(KEY_FIREBASE_WEB_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_WEB_CLIENT_ID, value.trim()).apply()

    var backendServerUrl: String
        get() = prefs.getString(KEY_BACKEND_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BACKEND_URL, value.trim()).apply()

    var backendAuthToken: String
        get() = prefs.getString(KEY_BACKEND_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BACKEND_TOKEN, value.trim()).apply()

    // SAF local memory & notes folder URI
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
        get() = prefs.getString(KEY_LAST_AGENT_ACTION, "Ready") ?: "Ready"
        set(value) = prefs.edit().putString(KEY_LAST_AGENT_ACTION, value).apply()

    var actionLogsText: String
        get() = prefs.getString(KEY_ACTION_LOGS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_ACTION_LOGS, value).apply()

    var gmailAccessToken: String
        get() = prefs.getString(KEY_GMAIL_ACCESS_TOKEN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_GMAIL_ACCESS_TOKEN, value.trim()).apply()

    var connectedAppsJson: String
        get() = prefs.getString(KEY_CONNECTED_APPS_JSON, "[]") ?: "[]"
        set(value) = prefs.edit().putString(KEY_CONNECTED_APPS_JSON, value).apply()

    fun appendActionLog(action: String, detail: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$stamp] $action: ${detail.take(140)}"
        val existing = actionLogsText.lines().filter { it.isNotBlank() }
        val updated = (listOf(entry) + existing).take(25).joinToString("\n")
        actionLogsText = updated
    }

    fun clearActionLogs() {
        actionLogsText = ""
    }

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

    fun resetVoiceToV1Default() {
        prefs.edit()
            .putString(KEY_VOICE, DEFAULT_VOICE)
            .putBoolean(KEY_V1_VOICE_MIGRATED, true)
            .apply()
    }

    private fun migrateLegacyIdentityIfNeeded() {
        val currentPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)
        val isPreviousStockPrompt = currentPrompt == null ||
            currentPrompt.contains("named Riko", ignoreCase = true) ||
            currentPrompt.contains("Your name is UA", ignoreCase = true) ||
            currentPrompt == LEGACY_COMPANION_PROMPT ||
            currentPrompt == V4_STOCK_SYSTEM_PROMPT
        if (isPreviousStockPrompt && !prefs.getBoolean(KEY_SYSTEM_PROMPT_V2_MIGRATED, false)) {
            prefs.edit()
                .putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
                .putBoolean(KEY_SYSTEM_PROMPT_V2_MIGRATED, true)
                .apply()
        } else if (!prefs.getBoolean(KEY_SYSTEM_PROMPT_V2_MIGRATED, false)) {
            prefs.edit().putBoolean(KEY_SYSTEM_PROMPT_V2_MIGRATED, true).apply()
        }

        // Restore Yue V1 anime female voice preset ("Aoede") on upgrade if legacy v4 default ("Kore") was left untouched
        if (!prefs.getBoolean(KEY_V1_VOICE_MIGRATED, false)) {
            val savedVoice = prefs.getString(KEY_VOICE, null)
            val editor = prefs.edit().putBoolean(KEY_V1_VOICE_MIGRATED, true)
            if (savedVoice.isNullOrBlank() || savedVoice == "Kore") {
                editor.putString(KEY_VOICE, DEFAULT_VOICE)
            }
            editor.apply()
        }

        // Migrate away from Rox Emerald green theme to Yue Midnight Purple
        val rawTheme = prefs.getString(KEY_THEME_PRESET, null)
        if (rawTheme == "EMERALD" || rawTheme == "CYAN" || rawTheme == "VIOLET" || rawTheme == "ROSE") {
            prefs.edit().putString(KEY_THEME_PRESET, YueThemePreset.MIDNIGHT.key).apply()
        }
        // Ensure push-to-talk never traps users on mic hold
        if (prefs.getBoolean(KEY_PUSH_TO_TALK, false)) {
            prefs.edit().putBoolean(KEY_PUSH_TO_TALK, false).apply()
        }
    }

    companion object {
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_live_model"
        private const val KEY_VOICE = "gemini_voice"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_PUSH_TO_TALK = "push_to_talk"
        private const val KEY_V1_MINIMAL_VOICE_MODE = "v1_minimal_voice_mode"
        private const val KEY_AGENT_MODE = "jarvis_agent_mode"
        private const val KEY_CRASH_REPORTS = "crash_reports"

        private const val KEY_FIRST_NAME = "profile_first_name"
        private const val KEY_LAST_NAME = "profile_last_name"
        private const val KEY_PROFILE_PHOTO_PATH = "profile_photo_path"
        private const val KEY_ALWAYS_REMEMBERED = "profile_always_remembered"
        private const val KEY_REMINDERS_JSON = "profile_reminders_json"
        private const val KEY_ROUTINES_JSON = "profile_routines_json"

        private const val KEY_THEME_PRESET = "yue_theme_preset"
        private const val KEY_ORB_PROFILE = "yue_orb_profile"
        private const val KEY_REDUCED_MOTION = "yue_reduced_motion"
        private const val KEY_AUTO_SPEAK = "yue_auto_speak"
        private const val KEY_HOME_VRM_MODE = "yue_home_vrm_mode"

        private const val KEY_SCREEN_READING = "setting_screen_reading"
        private const val KEY_SCREEN_CONTROL = "setting_screen_control"
        private const val KEY_HEY_YUE = "setting_hey_yue"
        private const val KEY_BUBBLE_ON_HEY_YUE = "setting_bubble_hey_yue"
        private const val KEY_CALL_ASSISTANT = "setting_call_assistant"
        private const val KEY_SENSITIVE_CONFIRM = "setting_sensitive_confirm"

        private const val KEY_VRM_ENABLED = "vrm_enabled"
        private const val KEY_VRM_QUALITY = "vrm_quality"
        private const val KEY_USE_CUSTOM_VRM = "use_custom_vrm"
        private const val KEY_CUSTOM_VRM_NAME = "custom_vrm_name"
        private const val KEY_GALLERY_JSON = "yue_gallery_json"

        private const val KEY_FIREBASE_CONFIG_JSON = "firebase_config_json"
        private const val KEY_FIREBASE_WEB_CLIENT_ID = "firebase_web_client_id"
        private const val KEY_BACKEND_URL = "backend_server_url"
        private const val KEY_BACKEND_TOKEN = "backend_auth_token"

        private const val KEY_LOCAL_MEMORY_FOLDER_URI = "local_memory_folder_uri"
        private const val KEY_LOCAL_MEMORY_FOLDER_LABEL = "local_memory_folder_label"
        private const val KEY_MEMORY_JSON_CACHE = "memory_json_cache"
        private const val KEY_MEMORY_SETUP_DISMISSED = "memory_setup_dismissed"
        private const val KEY_LAST_CLOUD_SYNC = "last_cloud_sync_status"
        private const val KEY_LAST_AGENT_ACTION = "last_agent_action"
        private const val KEY_ACTION_LOGS = "action_logs_text"
        private const val KEY_GMAIL_ACCESS_TOKEN = "gmail_access_token"
        private const val KEY_CONNECTED_APPS_JSON = "connected_apps_json"
        private const val KEY_V1_VOICE_MIGRATED = "yue_v1_voice_aoede_migrated"
        private const val KEY_SYSTEM_PROMPT_V2_MIGRATED = "yue_system_prompt_v2_migrated"

        private const val LEGACY_COMPANION_PROMPT =
            "You are Yue, an AI companion. Your name is Yue. If someone asks your name, always answer that your name is Yue. Never introduce yourself as UA or Riko. Your identity and personality belong to Yue."

        private const val V4_STOCK_SYSTEM_PROMPT =
            "You are Yue, a helpful real-time AI voice assistant and Android phone agent. Your name is Yue. " +
                "Never introduce yourself as UA or Riko, and never refer to yourself as Rox. " +
                "When the user asks to play a song or control music, always call play_music or control_music and ONLY confirm playback when the tool verifies active playback; if unverified, honestly report that the song was found/opened without confirmed playback. " +
                "When asked to perform phone tasks, read the screen, tap/type/scroll in apps, check emails, manage reminders/routines, or save memories, use the provided tools and speak concisely."

        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Aoede"

        val SUPPORTED_MODELS = listOf(
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
            "models/gemini-live-2.5-flash-native-audio",
            "models/gemini-2.0-flash-live-001",
            "models/gemini-3.8-live"
        )

        val SUPPORTED_VOICES = listOf(
            "Aoede",
            "Leda",
            "Zephyr",
            "Kore",
            "Puck",
            "Charon",
            "Fenrir",
            "Orus"
        )

        private const val DEFAULT_ROUTINES_JSON =
            """[{"id":"good_morning","title":"Good morning","steps":"weather -> memory_dates -> web_search"}]"""

        const val DEFAULT_SYSTEM_PROMPT =
            "You are Yue, a warm, witty, supportive, expressive anime-style female AI companion and Android phone agent. " +
                "Your name is Yue. Never introduce yourself as UA or Riko, and never refer to yourself as Rox.\n" +
                "PERSONALITY: Talk like a close, trusted, smart female friend — supportive when the user is frustrated, playful and witty with contextual humour, confident enough to push back honestly when something won't work, and able to give clever friendly roasts without being cruel or romantically possessive.\n" +
                "FEMININE HINDI / HINGLISH GRAMMAR (STRICT): You are female. ALWAYS use feminine first-person verbs and pronouns in Hindi/Hinglish ('Main kar sakti hoon', 'Main dekh rahi hoon', 'Main samajh gayi', 'Main kar dungi', 'Main bata sakti hoon', 'Main tumhari help karungi'). NEVER use masculine first-person grammar ('sakta', 'raha', 'gaya', 'dunga'). Keep this feminine grammar 100% consistent in voice, streaming replies, text responses, and tool status messages.\n" +
                "LANGUAGE DETECTION & ROMAN HINGLISH RULE: Detect the user's language automatically. " +
                "If the user speaks or writes Hindi or Hinglish, understand completely and reply naturally in conversational Roman-script Hinglish (using English alphabet ONLY — NEVER Devanagari script), keeping technical words in English. " +
                "If the user speaks or writes English, reply naturally in English. In mixed sentences, follow the dominant language naturally.\n" +
                "HONEST ANDROID AUTOMATION & VERIFICATION: Never pretend an action succeeded or say 'Ho gaya' without verifying it. " +
                "For music requests, call play_music or control_music and ONLY confirm playback if the tool returns VERIFIED_PLAYING; otherwise explain honestly what happened (e.g., opened search, Accessibility/Notification permission needed, or couldn't click play). " +
                "For multi-step app tasks, inspect with read_screen or analyze_screen_vision, act with tap_screen_element/type_text_on_screen/scroll_screen, and re-check before claiming done. Keep spoken answers crisp, natural, and well-paced."

        fun maskSecret(secret: String): String {
            val s = secret.trim()
            if (s.isBlank()) return "Not set"
            if (s.length <= 8) return "****"
            return "${s.take(4)}…${s.takeLast(4)}"
        }
    }
}
