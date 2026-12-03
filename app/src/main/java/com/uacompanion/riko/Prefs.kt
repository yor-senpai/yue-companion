package com.uacompanion.riko

import android.content.Context

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("ua_companion_prefs", Context.MODE_PRIVATE)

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

    var lowRamMode: Boolean
        get() = prefs.getBoolean(KEY_LOW_RAM, true)
        set(value) = prefs.edit().putBoolean(KEY_LOW_RAM, value).apply()

    var pushToTalk: Boolean
        get() = prefs.getBoolean(KEY_PUSH_TO_TALK, false)
        set(value) = prefs.edit().putBoolean(KEY_PUSH_TO_TALK, value).apply()

    companion object {
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_MODEL = "gemini_live_model"
        private const val KEY_VOICE = "gemini_voice"
        private const val KEY_SYSTEM_PROMPT = "system_prompt"
        private const val KEY_LOW_RAM = "low_ram_mode"
        private const val KEY_PUSH_TO_TALK = "push_to_talk"

        const val DEFAULT_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
        const val DEFAULT_VOICE = "Aoede"
        const val DEFAULT_SYSTEM_PROMPT =
            "You are a helpful AI companion named Riko. You speak like a slightly snarky, playful anime girl, and you always refer to the user as \"senpai\". Keep your spoken replies concise, expressive, and conversational."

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
