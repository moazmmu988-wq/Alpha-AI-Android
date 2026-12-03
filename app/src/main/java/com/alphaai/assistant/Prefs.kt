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

    /** Prefer on-device models over the cloud API when a model is downloaded. */
    var preferLocal: Boolean
        get() = sp.getBoolean(KEY_PREFER_LOCAL, true)
        set(value) = sp.edit().putBoolean(KEY_PREFER_LOCAL, value).apply()

    var genMaxTokens: Int
        get() = sp.getInt(KEY_MAX_TOKENS, 512)
        set(value) = sp.edit().putInt(KEY_MAX_TOKENS, value.coerceIn(32, 4096)).apply()

    var genContextSize: Int
        get() = sp.getInt(KEY_CONTEXT_SIZE, 2048)
        set(value) = sp.edit().putInt(KEY_CONTEXT_SIZE, value.coerceIn(512, 8192)).apply()

    var genThreads: Int
        get() = sp.getInt(KEY_THREADS, 4)
        set(value) = sp.edit().putInt(KEY_THREADS, value.coerceIn(1, 8)).apply()

    var genTemperature: Float
        get() = sp.getFloat(KEY_TEMPERATURE, 0.7f)
        set(value) = sp.edit().putFloat(KEY_TEMPERATURE, value.coerceIn(0f, 2f)).apply()

    var genTopP: Float
        get() = sp.getFloat(KEY_TOP_P, 0.9f)
        set(value) = sp.edit().putFloat(KEY_TOP_P, value.coerceIn(0.05f, 1f)).apply()

    var genTopK: Int
        get() = sp.getInt(KEY_TOP_K, 40)
        set(value) = sp.edit().putInt(KEY_TOP_K, value.coerceIn(0, 200)).apply()

    var genSeed: Int
        get() = sp.getInt(KEY_SEED, -1)
        set(value) = sp.edit().putInt(KEY_SEED, value).apply()

    /** "system", "ar" or "en" - the app's UI language. */
    var appLanguage: String
        get() = sp.getString(KEY_APP_LANG, "system") ?: "system"
        set(value) = sp.edit().putString(KEY_APP_LANG, value).apply()

    /** Only download models on unmetered (Wi-Fi) connections. */
    var wifiOnlyDownloads: Boolean
        get() = sp.getBoolean(KEY_WIFI_ONLY, false)
        set(value) = sp.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    /** Global voice speed multiplier for spoken replies. */
    var voiceSpeed: Float
        get() = sp.getFloat(KEY_VOICE_SPEED, 1.0f)
        set(value) = sp.edit().putFloat(KEY_VOICE_SPEED, value.coerceIn(0.5f, 2f)).apply()

    /** Keep the screen on while a chat is open. */
    var keepScreenOn: Boolean
        get() = sp.getBoolean(KEY_KEEP_SCREEN_ON, false)
        set(value) = sp.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    /** In background mode, only react when the phrase starts with "alpha"/"ألفا". */
    var wakeWordEnabled: Boolean
        get() = sp.getBoolean(KEY_WAKE_WORD, false)
        set(value) = sp.edit().putBoolean(KEY_WAKE_WORD, value).apply()

    // ---- per-persona extra prompt (augments, never replaces, the persona) ----

    fun extraPrompt(personaName: String): String =
        sp.getString(KEY_EXTRA_PREFIX + personaName, "") ?: ""

    fun setExtraPrompt(personaName: String, text: String) =
        sp.edit().putString(KEY_EXTRA_PREFIX + personaName, text).apply()

    var permissionsAsked: Boolean
        get() = sp.getBoolean(KEY_PERMS_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_PERMS_ASKED, value).apply()

    /** The chat model the user picked in the Models tab (m0..m3), or null. */
    var activeModelId: String?
        get() = sp.getString(KEY_ACTIVE_MODEL, null)
        set(value) = sp.edit().putString(KEY_ACTIVE_MODEL, value).apply()

    /** Use the downloaded HD neural voice for Arabic replies. */
    var neuralVoiceEnabled: Boolean
        get() = sp.getBoolean(KEY_NEURAL_VOICE, true)
        set(value) = sp.edit().putBoolean(KEY_NEURAL_VOICE, value).apply()

    /** Background listening mode (foreground service). */
    var backgroundListening: Boolean
        get() = sp.getBoolean(KEY_BG_LISTENING, false)
        set(value) = sp.edit().putBoolean(KEY_BG_LISTENING, value).apply()

    /** Persona used by the background listener. */
    var backgroundPersona: String
        get() = sp.getString(KEY_BG_PERSONA, "KITTY") ?: "KITTY"
        set(value) = sp.edit().putString(KEY_BG_PERSONA, value).apply()

    // ---- downloaded models ----

    fun isModelDownloaded(key: String): Boolean =
        sp.getStringSet(KEY_MODELS, emptySet())?.contains(key) == true

    fun setModelDownloaded(key: String, downloaded: Boolean) {
        val set = sp.getStringSet(KEY_MODELS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (downloaded) set.add(key) else set.remove(key)
        sp.edit().putStringSet(KEY_MODELS, set).apply()
    }

    fun clearDownloadedModels() = sp.edit().remove(KEY_MODELS).apply()

    // ---- per-character chat history ----

    fun chatHistory(personaName: String): String =
        sp.getString(KEY_CHAT_PREFIX + personaName, "[]") ?: "[]"

    fun saveChatHistory(personaName: String, json: String) =
        sp.edit().putString(KEY_CHAT_PREFIX + personaName, json).apply()

    fun clearChatHistory(personaName: String) =
        sp.edit().remove(KEY_CHAT_PREFIX + personaName).apply()

    companion object {
        private const val KEY_API_BASE = "api_base"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_API_MODEL = "api_model"
        private const val KEY_TTS = "tts_enabled"
        private const val KEY_VOICE_LANG = "voice_lang"
        private const val KEY_PREFER_LOCAL = "prefer_local"
        private const val KEY_MAX_TOKENS = "gen_max_tokens"
        private const val KEY_CONTEXT_SIZE = "gen_context_size"
        private const val KEY_THREADS = "gen_threads"
        private const val KEY_TEMPERATURE = "gen_temperature"
        private const val KEY_TOP_P = "gen_top_p"
        private const val KEY_TOP_K = "gen_top_k"
        private const val KEY_SEED = "gen_seed"
        private const val KEY_APP_LANG = "app_language"
        private const val KEY_WIFI_ONLY = "wifi_only_downloads"
        private const val KEY_VOICE_SPEED = "voice_speed"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        private const val KEY_WAKE_WORD = "wake_word_enabled"
        private const val KEY_EXTRA_PREFIX = "extra_prompt_"
        private const val KEY_PERMS_ASKED = "permissions_asked"
        private const val KEY_ACTIVE_MODEL = "active_model_id"
        private const val KEY_NEURAL_VOICE = "neural_voice_enabled"
        private const val KEY_BG_LISTENING = "background_listening"
        private const val KEY_BG_PERSONA = "background_persona"
        private const val KEY_MODELS = "downloaded_models"
        private const val KEY_CHAT_PREFIX = "chat_history_"

        const val DEFAULT_API_BASE = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
    }
}
