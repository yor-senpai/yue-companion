package com.uacompanion.riko

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    var vrmQuality: VrmQuality
        get() = VrmQuality.fromName(prefs.getString(KEY_VRM_QUALITY, VrmQuality.AUTOMATIC.name))
        set(value) = prefs.edit().putString(KEY_VRM_QUALITY, value.name).apply()

    var pushToTalk: Boolean
        get() = prefs.getBoolean(KEY_PUSH_TO_TALK, false)
        set(value) = prefs.edit().putBoolean(KEY_PUSH_TO_TALK, value).apply()

    var useCustomVrm: Boolean
        get() = prefs.getBoolean(KEY_USE_CUSTOM_VRM, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_CUSTOM_VRM, value).apply()

    var customVrmName: String
        get() = prefs.getString(KEY_CUSTOM_VRM_NAME, DEFAULT_AVATAR_LABEL) ?: DEFAULT_AVATAR_LABEL
        set(value) = prefs.edit().putString(KEY_CUSTOM_VRM_NAME, value).apply()

    var baselineBenchmark: String
        get() = prefs.getString(KEY_BASELINE_BENCHMARK, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BASELINE_BENCHMARK, value).apply()

    var latestBenchmark: String
        get() = prefs.getString(KEY_LATEST_BENCHMARK, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LATEST_BENCHMARK, value).apply()

    // Firebase runtime configuration (when google-services.json isn't baked at compile time)
    var firebaseConfigJson: String
        get() = prefs.getString(KEY_FIREBASE_CONFIG_JSON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_CONFIG_JSON, value).apply()

    var firebaseWebClientId: String
        get() = prefs.getString(KEY_FIREBASE_WEB_CLIENT_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_FIREBASE_WEB_CLIENT_ID, value.trim()).apply()

    // SAF local memory folder URI (like AntiGem memory files)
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

    fun resetAvatarToDefault() {
        prefs.edit()
            .putBoolean(KEY_USE_CUSTOM_VRM, false)
            .putString(KEY_CUSTOM_VRM_NAME, DEFAULT_AVATAR_LABEL)
            .apply()
    }

    private fun migrateLegacyIdentityIfNeeded() {
        val editor = prefs.edit()
        var changed = false

        val currentPrompt = prefs.getString(KEY_SYSTEM_PROMPT, null)
        if (currentPrompt != null &&
            (currentPrompt.contains("named Riko", ignoreCase = true) ||
                currentPrompt.contains("Your name is UA", ignoreCase = true))
        ) {
            editor.putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT)
            changed = true
        }

        val currentAvatar = prefs.getString(KEY_CUSTOM_VRM_NAME, null)
        if (currentAvatar == "UA Default (sample_avatar.vrm)") {
            editor.putString(KEY_CUSTOM_VRM_NAME, DEFAULT_AVATAR_LABEL)
            changed = true
        }

        if (changed) editor.apply()
    }

    companion object {
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_live_model"
        private const val KEY_VOICE = "gemini_voice"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_VRM_QUALITY = "vrm_quality"
        private const val KEY_PUSH_TO_TALK = "push_to_talk"
        private const val KEY_USE_CUSTOM_VRM = "use_custom_vrm"
        private const val KEY_CUSTOM_VRM_NAME = "custom_vrm_name"
        private const val KEY_BASELINE_BENCHMARK = "baseline_benchmark"
        private const val KEY_LATEST_BENCHMARK = "latest_benchmark"
        private const val KEY_CRASH_REPORTS = "crash_reports"
        private const val KEY_FIREBASE_CONFIG_JSON = "firebase_config_json"
        private const val KEY_FIREBASE_WEB_CLIENT_ID = "firebase_web_client_id"
        private const val KEY_LOCAL_MEMORY_FOLDER_URI = "local_memory_folder_uri"
        private const val KEY_LOCAL_MEMORY_FOLDER_LABEL = "local_memory_folder_label"
        private const val KEY_MEMORY_JSON_CACHE = "memory_json_cache"
        private const val KEY_MEMORY_SETUP_DISMISSED = "memory_setup_dismissed"
        private const val KEY_LAST_CLOUD_SYNC = "last_cloud_sync_status"

        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Aoede"
        const val DEFAULT_AVATAR_LABEL = "Yue Default (sample_avatar.vrm)"

        const val DEFAULT_SYSTEM_PROMPT =
            "You are Yue, an AI companion. Your name is Yue. If someone asks your name, always answer that your name is Yue. Never introduce yourself as UA or Riko. Your identity and personality belong to Yue."

        val SUPPORTED_MODELS = listOf(
            "models/gemini-2.5-flash-native-audio-preview-12-2025",
            "models/gemini-live-2.5-flash-native-audio",
            "models/gemini-2.0-flash-live-001"
        )

        val SUPPORTED_VOICES = listOf(
            "Aoede",
            "Kore",
            "Zephyr",
            "Leda",
            "Puck",
            "Charon",
            "Fenrir",
            "Orus"
        )
    }
}
