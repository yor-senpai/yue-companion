package com.uacompanion.riko

import android.content.Context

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
        get() = VrmQuality.fromName(prefs.getString(KEY_VRM_QUALITY, VrmQuality.MEDIUM.name))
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
        val current = prefs.getString(KEY_SYSTEM_PROMPT, null)
        if (current != null && current.contains("named Riko", ignoreCase = true)) {
            prefs.edit().putString(KEY_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT).apply()
        }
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

        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Aoede"
        const val DEFAULT_AVATAR_LABEL = "UA Default (sample_avatar.vrm)"

        const val DEFAULT_SYSTEM_PROMPT =
            "You are UA, an AI companion. Your name is UA. If someone asks your name, always answer that your name is UA. Never introduce yourself as Riko. Your identity and personality belong to UA."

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
