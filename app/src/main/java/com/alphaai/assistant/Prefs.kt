package com.alphaai.assistant

import android.content.Context
import android.content.SharedPreferences

/** Simple wrapper around SharedPreferences for app settings. */
class Prefs(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("alpha_ai_prefs", Context.MODE_PRIVATE)

    var apiBase: String
        get() = sp.getString(KEY_API_BASE, DEFAULT_API_BASE) ?: DEFAULT_API_BASE
        set(value) = sp.edit().putString(KEY_API_BASE, value.trim()).apply()

    var apiKey: String
        get() = sp.getString(KEY_API_KEY, "") ?: ""
        set(value) = sp.edit().putString(KEY_API_KEY, value.trim()).apply()

    var apiModel: String
        get() = sp.getString(KEY_API_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = sp.edit().putString(KEY_API_MODEL, value.trim()).apply()

    var ttsEnabled: Boolean
        get() = sp.getBoolean(KEY_TTS, true)
        set(value) = sp.edit().putBoolean(KEY_TTS, value).apply()

    /** "ar-EG" or "en-US" */
    var voiceLanguage: String
        get() = sp.getString(KEY_VOICE_LANG, "ar-EG") ?: "ar-EG"
        set(value) = sp.edit().putString(KEY_VOICE_LANG, value).apply()

    companion object {
        private const val KEY_API_BASE = "api_base"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_API_MODEL = "api_model"
        private const val KEY_TTS = "tts_enabled"
        private const val KEY_VOICE_LANG = "voice_lang"

        const val DEFAULT_API_BASE = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
    }
}
