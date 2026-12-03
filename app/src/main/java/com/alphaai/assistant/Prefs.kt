package com.alphaai.assistant

import android.content.Context
import android.content.SharedPreferences

/** Simple wrapper around SharedPreferences for app settings. */
class Prefs(context: Context) {

    // SafePrefs never throws: a corrupted file falls back to defaults instead
    // of crashing the first screen after a restart.
    private val sp: SharedPreferences =
        SafePrefs.wrap(context, "alpha_ai_prefs")

    var apiBase: String
        get() = sp.getString(KEY_API_BASE, DEFAULT_API_BASE) ?: DEFAULT_API_BASE
        set(value) {
            // An API key must never travel over plain HTTP. Localhost is the
            // one exception (a server running on the phone itself).
            val clean = value.trim().trimEnd('/')
            val isLocal = clean.contains("localhost") || clean.contains("127.0.0.1") ||
                clean.contains("10.0.2.2")
            val safe = if (clean.startsWith("http://") && !isLocal)
                "https://" + clean.removePrefix("http://") else clean
            sp.edit().putString(KEY_API_BASE, safe).apply()
        }

    /**
     * The API key is never stored in clear text: it is encrypted with an
     * Android Keystore key. A legacy plaintext value is migrated on first read.
     */
    var apiKey: String
        get() {
            val stored = sp.getString(KEY_API_KEY_ENC, "") ?: ""
            if (stored.isNotEmpty()) {
                val plain = SecretStore.decrypt(stored)
                if (plain != null) return plain
                // Saved while the Keystore was unavailable: the value is the
                // key itself. Seal it now and keep working - a key must never
                // look "lost" just because it was stored unsealed.
                if (!stored.startsWith("v1:")) {
                    SecretStore.encrypt(stored)?.let { sealed ->
                        sp.edit().putString(KEY_API_KEY_ENC, sealed).commit()
                    }
                    return stored
                }
                // Sealed but unreadable (Keystore key reset). Keep the bytes,
                // say so, and never wipe them.
                AppLog.add("keys", "stored key cannot be decrypted")
                return ""
            }
            // Legacy plaintext from an older build: migrate and wipe it
            val legacy = sp.getString(KEY_API_KEY, "") ?: ""
            if (legacy.isNotEmpty()) {
                val encrypted = SecretStore.encrypt(legacy)
                sp.edit().putString(KEY_API_KEY_ENC, encrypted ?: legacy)
                    .remove(KEY_API_KEY).apply()
                return legacy
            }
            return ""
        }
        set(value) {
            val clean = value.trim()
            val encrypted = if (clean.isEmpty()) "" else SecretStore.encrypt(clean)
            // commit(), not apply(): a crash right after saving must not lose
            // the key, and the user must never have to type it twice.
            sp.edit().putString(KEY_API_KEY_ENC, encrypted ?: clean)
                .remove(KEY_API_KEY).commit()
        }

    var apiModel: String
        get() = sp.getString(KEY_API_MODEL, DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(value) = sp.edit().putString(KEY_API_MODEL, value.trim()).apply()

    /** gemini | openrouter | custom - all through the same OpenAI-shape client. */
    var cloudProvider: String
        get() = sp.getString(KEY_CLOUD_PROVIDER, CloudProviders.GEMINI)
            ?: CloudProviders.GEMINI
        set(value) = sp.edit().putString(KEY_CLOUD_PROVIDER, value).apply()

    /** Ids the provider itself listed for this key, newest discovery wins. */
    var cloudModelsCache: String
        get() = sp.getString(KEY_CLOUD_MODELS, "") ?: ""
        set(value) = sp.edit()
            .putString(KEY_CLOUD_MODELS, value)
            .putLong(KEY_CLOUD_MODELS_AT, System.currentTimeMillis())
            .apply()

    /** When the cached list was fetched, so it is refreshed instead of trusted. */
    val cloudModelsAt: Long
        get() = sp.getLong(KEY_CLOUD_MODELS_AT, 0L)

    /** Model picked from the provider's live list; empty means its default. */
    var cloudModel: String
        get() = sp.getString(KEY_CLOUD_MODEL, "") ?: ""
        set(value) = sp.edit().putString(KEY_CLOUD_MODEL, value.trim()).apply()

    /**
     * "خليها على الجهاز بس" for the whole chat: nothing leaves the phone even
     * when a cloud key is set.
     */
    /** Offline safety net: answer from the phone model when the cloud fails. */
    var allowLocalFallback: Boolean
        get() = sp.getBoolean(KEY_LOCAL_FALLBACK, true)
        set(value) = sp.edit().putBoolean(KEY_LOCAL_FALLBACK, value).apply()

    var chatLocalOnly: Boolean
        get() = sp.getBoolean(KEY_CHAT_LOCAL_ONLY, false)
        set(value) = sp.edit().putBoolean(KEY_CHAT_LOCAL_ONLY, value).apply()

    /** The model string the cloud request actually sends. */
    fun effectiveCloudModel(): String {
        val p = CloudProviders.byId(cloudProvider)
        if (cloudModel.isNotBlank()) return cloudModel
        if (p.fallbackModel.isNotBlank()) return p.fallbackModel
        return apiModel
    }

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

    /** The user chose "load anyway" for this model: never block it again. */
    fun ramOverride(modelId: String): Boolean =
        sp.getBoolean("ram_override_$modelId", false)

    fun setRamOverride(modelId: String, allow: Boolean) =
        sp.edit().putBoolean("ram_override_$modelId", allow).apply()

    /** True once we told the user that the 0.5B model is a poor fit for Arabic. */
    var tinyModelHintShown: Boolean
        get() = sp.getBoolean("tiny_model_hint", false)
        set(value) = sp.edit().putBoolean("tiny_model_hint", value).apply()

    /** Speed mode: shortest prompt, no memories, short answers. */
    var quickMode: Boolean
        get() = sp.getBoolean(KEY_QUICK_MODE, false)
        set(value) = sp.edit().putBoolean(KEY_QUICK_MODE, value).apply()

    // ---- last thing the assistant said (for "repeat that") ----

    var lastSpokenText: String
        get() = sp.getString(KEY_LAST_SPOKEN, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_SPOKEN, value.takeLast(4000)).apply()

    // ---- unsent draft, per persona (survives leaving the screen) ----

    fun draft(personaName: String): String =
        sp.getString(KEY_DRAFT_PREFIX + personaName, "") ?: ""

    fun setDraft(personaName: String, text: String) =
        sp.edit().putString(KEY_DRAFT_PREFIX + personaName, text.take(4000)).apply()

    // ---- per-persona full prompt override (empty = built-in prompt) ----

    fun promptOverride(personaName: String): String =
        sp.getString(KEY_OVERRIDE_PREFIX + personaName, "") ?: ""

    fun setPromptOverride(personaName: String, text: String) =
        sp.edit().putString(KEY_OVERRIDE_PREFIX + personaName, text.trim()).apply()

    /** Per-persona voice tuning multipliers (1.0 = persona default). */
    fun personaPitchFactor(personaName: String): Float =
        sp.getFloat(KEY_PITCH_PREFIX + personaName, 1.0f)

    fun setPersonaPitchFactor(personaName: String, v: Float) =
        sp.edit().putFloat(KEY_PITCH_PREFIX + personaName, v.coerceIn(0.5f, 2f)).apply()

    fun personaRateFactor(personaName: String): Float =
        sp.getFloat(KEY_RATE_PREFIX + personaName, 1.0f)

    fun setPersonaRateFactor(personaName: String, v: Float) =
        sp.edit().putFloat(KEY_RATE_PREFIX + personaName, v.coerceIn(0.5f, 2f)).apply()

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

    // ---- v5 settings ----

    /** Auto = half the CPU cores, capped to a stable range. */
    var autoThreads: Boolean
        get() = sp.getBoolean(KEY_AUTO_THREADS, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_THREADS, value).apply()

    /** Auto-lower the context size when free RAM is tight. */
    var autoContext: Boolean
        get() = sp.getBoolean(KEY_AUTO_CONTEXT, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_CONTEXT, value).apply()

    /** How many past turns the on-device model sees (2-12). */
    var historyTurns: Int
        get() = sp.getInt(KEY_HISTORY_TURNS, 6)
        set(value) = sp.edit().putInt(KEY_HISTORY_TURNS, value.coerceIn(2, 12)).apply()

    /** "system", "dark" or "light". */
    var themeMode: String
        get() = sp.getString(KEY_THEME, "system") ?: "system"
        set(value) = sp.edit().putString(KEY_THEME, value).apply()

    /** Chat text size scale (0.85-1.30). */
    var chatFontScale: Float
        get() = sp.getFloat(KEY_FONT_SCALE, 1.0f)
        set(value) = sp.edit().putFloat(KEY_FONT_SCALE, value.coerceIn(0.85f, 1.30f)).apply()

    /** Persona that opens when tapping Chat from home. */
    var defaultPersona: String
        get() = sp.getString(KEY_DEFAULT_PERSONA, "KITTY") ?: "KITTY"
        set(value) = sp.edit().putString(KEY_DEFAULT_PERSONA, value).apply()

    /** "home" or "chat" - which screen the app opens on. */
    var startScreen: String
        get() = sp.getString(KEY_START_SCREEN, "home") ?: "home"
        set(value) = sp.edit().putString(KEY_START_SCREEN, value).apply()

    /** When off, only voice questions get spoken answers (typed = silent). */
    var speakTypedReplies: Boolean
        get() = sp.getBoolean(KEY_SPEAK_TYPED, true)
        set(value) = sp.edit().putBoolean(KEY_SPEAK_TYPED, value).apply()

    /** Short tone when background mode starts listening again. */
    var listeningBeep: Boolean
        get() = sp.getBoolean(KEY_LISTENING_BEEP, true)
        set(value) = sp.edit().putBoolean(KEY_LISTENING_BEEP, value).apply()

    /** Global voice pitch multiplier (0.5-2.0) on top of the persona pitch. */
    var voicePitch: Float
        get() = sp.getFloat(KEY_VOICE_PITCH, 1.0f)
        set(value) = sp.edit().putFloat(KEY_VOICE_PITCH, value.coerceIn(0.5f, 2f)).apply()

    /** Auto-scroll to the newest message in chat. */
    var autoScroll: Boolean
        get() = sp.getBoolean(KEY_AUTO_SCROLL, true)
        set(value) = sp.edit().putBoolean(KEY_AUTO_SCROLL, value).apply()

    /** Preload the active model when a chat opens (faster first reply). */
    var warmupModel: Boolean
        get() = sp.getBoolean(KEY_WARMUP, false)
        set(value) = sp.edit().putBoolean(KEY_WARMUP, value).apply()

    /** Generation timeout in seconds (30-600). */
    var genTimeoutSec: Int
        get() = sp.getInt(KEY_GEN_TIMEOUT, 180)
        set(value) = sp.edit().putInt(KEY_GEN_TIMEOUT, value.coerceIn(30, 600)).apply()

    /** One-shot override: load the active model even if the RAM check fails. */
    var forceHeavyModel: Boolean
        get() = sp.getBoolean(KEY_FORCE_HEAVY, false)
        set(value) = sp.edit().putBoolean(KEY_FORCE_HEAVY, value).apply()

    /** Haptic feedback on chat buttons. */
    var hapticsEnabled: Boolean
        get() = sp.getBoolean(KEY_HAPTICS, true)
        set(value) = sp.edit().putBoolean(KEY_HAPTICS, value).apply()

    /** Last app version that showed the What's-New dialog. */
    var whatsNewShownFor: String
        get() = sp.getString(KEY_WHATS_NEW, "") ?: ""
        set(value) = sp.edit().putString(KEY_WHATS_NEW, value).apply()

    /** First-run onboarding completed. */
    var onboardingDone: Boolean
        get() = sp.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = sp.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    /** Day-of-epoch when the auto update check last ran (max once a day). */
    var lastUpdateCheckDay: Long
        get() = sp.getLong(KEY_UPDATE_CHECK_DAY, 0L)
        set(value) = sp.edit().putLong(KEY_UPDATE_CHECK_DAY, value).apply()

    /** True while an accessibility confirmation is pending user approval. */
    var pendingDestructiveAction: String
        get() = sp.getString(KEY_PENDING_DESTRUCTIVE, "") ?: ""
        set(value) = sp.edit().putString(KEY_PENDING_DESTRUCTIVE, value).apply()

    /** Manually picked Android TTS voice name (empty = auto best quality). */
    var selectedVoiceName: String
        get() = sp.getString(KEY_SELECTED_VOICE, "") ?: ""
        set(value) = sp.edit().putString(KEY_SELECTED_VOICE, value).apply()

    // ---- voice and listening ----

    /** Silence before a spoken utterance is considered finished. */
    var voiceSilenceMs: Int
        get() = sp.getInt("voice_silence_ms", 1200)
        set(value) = sp.edit().putInt("voice_silence_ms", value).apply()

    /** Hands-free: keep listening after every reply. */
    var handsFreeEnabled: Boolean
        get() = sp.getBoolean("hands_free", false)
        set(value) = sp.edit().putBoolean("hands_free", value).apply()

    var wakeWord: String
        get() = sp.getString("wake_word", "يا كيتي") ?: "يا كيتي"
        set(value) = sp.edit().putString("wake_word", value).apply()

    var voiceHaptics: Boolean
        get() = sp.getBoolean("voice_haptics", true)
        set(value) = sp.edit().putBoolean("voice_haptics", value).apply()

    /** Duck other audio while listening instead of ignoring it. */
    var duckOthers: Boolean
        get() = sp.getBoolean("voice_duck", true)
        set(value) = sp.edit().putBoolean("voice_duck", value).apply()

    /** Switch recognition language per utterance (Arabic vs English). */
    var autoLanguage: Boolean
        get() = sp.getBoolean("voice_auto_lang", true)
        set(value) = sp.edit().putBoolean("voice_auto_lang", value).apply()

    /** Show words in the input field while he is still speaking. */
    var showPartials: Boolean
        get() = sp.getBoolean("voice_partials", true)
        set(value) = sp.edit().putBoolean("voice_partials", value).apply()

    /** Ignore the assistant's own voice coming back through the mic. */
    var echoGuard: Boolean
        get() = sp.getBoolean("voice_echo_guard", true)
        set(value) = sp.edit().putBoolean("voice_echo_guard", value).apply()

    var voiceBluetooth: Boolean
        get() = sp.getBoolean("voice_bluetooth", true)
        set(value) = sp.edit().putBoolean("voice_bluetooth", value).apply()

    /** Cloud neural voice (Gemini TTS) before any on-device engine. */
    var cloudVoiceEnabled: Boolean
        get() = sp.getBoolean("cloud_voice", true)
        set(value) = sp.edit().putBoolean("cloud_voice", value).apply()

    /** Prebuilt Gemini voice name (Kore, Puck, Aoede, ...). */
    var cloudVoiceName: String
        get() = sp.getString("cloud_voice_name", "Kore") ?: "Kore"
        set(value) = sp.edit().putString("cloud_voice_name", value).apply()

    /**
     * The floating bubble over other apps. On by default: the only thing that
     * should stand between him and the bubble is the Android permission, not a
     * switch he has to find. The switch exists to turn it off.
     */
    var bubbleEnabled: Boolean
        get() = sp.getBoolean("bubble_on", true)
        set(value) = sp.edit().putBoolean("bubble_on", value).apply()

    /**
     * How he talks to the assistant: "voice" listens on its own, "text" waits
     * for the keyboard. One tap switches, no button to press every time.
     */
    var inputMode: String
        get() = sp.getString("input_mode", "voice") ?: "voice"
        set(value) = sp.edit().putString("input_mode", value).apply()

    /**
     * Send the raw microphone audio to the model instead of a transcript.
     *
     * On by default: the model hears the room, the wake phrase and the request
     * from the same stream, so nothing is lost to a text pass first.
     */
    var rawAudioMode: Boolean
        get() = sp.getBoolean("raw_audio_mode", true)
        set(value) = sp.edit().putBoolean("raw_audio_mode", value).apply()

    /** The one-time explanation card in the chat has been shown and acted on. */
    var bubbleCardSeen: Boolean
        get() = sp.getBoolean("bubble_card_seen", false)
        set(value) = sp.edit().putBoolean("bubble_card_seen", value).apply()

    var bubbleX: Int
        get() = sp.getInt("bubble_x", 0)
        set(value) = sp.edit().putInt("bubble_x", value).apply()

    /** Put the bubble back after a reboot. */
    var bubbleOnBoot: Boolean
        get() = sp.getBoolean("bubble_boot", true)
        set(value) = sp.edit().putBoolean("bubble_boot", value).apply()

    var bubbleY: Int
        get() = sp.getInt("bubble_y", 320)
        set(value) = sp.edit().putInt("bubble_y", value).apply()

    /** Utterance history as JSON, newest first, capped at 100 rows. */
    var voiceHistoryJson: String
        get() = sp.getString("voice_history", "[]") ?: "[]"
        set(value) = sp.edit().putString("voice_history", value).apply()

    /** Answer length: "short", "normal", "long". */
    var replyLength: String
        get() = sp.getString("reply_length", "normal") ?: "normal"
        set(value) = sp.edit().putString("reply_length", value).apply()

    // ---- degraded mode: a model the phone killed once, retried lighter ----

    fun modelDegraded(modelId: String): Boolean =
        sp.getBoolean("degraded_$modelId", false)

    fun setModelDegraded(modelId: String, degraded: Boolean) =
        sp.edit().putBoolean("degraded_$modelId", degraded).apply()

    fun killCount(modelId: String): Int = sp.getInt("kills_$modelId", 0)

    fun bumpKillCount(modelId: String): Int {
        val next = killCount(modelId) + 1
        sp.edit().putInt("kills_$modelId", next).apply()
        return next
    }

    // ---- rolling digest of the conversation ----

    fun digest(personaName: String): String =
        sp.getString("digest_$personaName", "") ?: ""

    /** Keeps the last [maxLines] digest lines, newest last. */
    fun addDigestLine(personaName: String, line: String, maxLines: Int = 8) {
        val clean = line.trim().replace("\n", " ")
        if (clean.isEmpty()) return
        val lines = (digest(personaName).lines().filter { it.isNotBlank() } + clean)
            .takeLast(maxLines)
        sp.edit().putString("digest_$personaName", lines.joinToString("\n")).apply()
    }

    fun clearDigest(personaName: String) =
        sp.edit().remove("digest_$personaName").apply()

    // ---- favorite messages ----

    /** Starred messages: "persona|isUser|text" lines, newest last, max 100. */
    fun favorites(): List<String> =
        (sp.getString(KEY_FAVORITES, "") ?: "")
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }

    fun addFavorite(personaName: String, isUser: Boolean, text: String) {
        val entry = personaName + "|" + (if (isUser) "u" else "a") + "|" + text
        val list = (favorites() + entry).takeLast(100)
        sp.edit().putString(KEY_FAVORITES, list.joinToString("\n")).apply()
    }

    fun clearFavorites() = sp.edit().remove(KEY_FAVORITES).apply()

    // ---- on-device long-term memory ----

    /** Facts the user asked Alpha to remember, one per line, local only. */
    fun memories(): List<String> =
        (sp.getString(KEY_MEMORIES, "") ?: "")
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }

    fun addMemory(fact: String) {
        val facts = memories().toMutableList()
        if (facts.none { it.equals(fact, ignoreCase = true) }) facts.add(fact)
        // Keep it bounded: newest 50 facts
        sp.edit().putString(KEY_MEMORIES, facts.takeLast(50).joinToString("\n")).apply()
    }

    fun removeMemory(containing: String): Boolean {
        val facts = memories()
        val kept = facts.filter { !it.contains(containing, ignoreCase = true) }
        val removed = kept.size != facts.size
        if (removed) sp.edit().putString(KEY_MEMORIES, kept.joinToString("\n")).apply()
        return removed
    }

    fun clearMemories() = sp.edit().remove(KEY_MEMORIES).apply()

    // ---- session stats ----

    var totalTokensGenerated: Long
        get() = sp.getLong(KEY_TOTAL_TOKENS, 0L)
        set(value) = sp.edit().putLong(KEY_TOTAL_TOKENS, value).apply()

    var totalRepliesGenerated: Long
        get() = sp.getLong(KEY_TOTAL_REPLIES, 0L)
        set(value) = sp.edit().putLong(KEY_TOTAL_REPLIES, value).apply()

    var totalTokSec: Float
        get() = sp.getFloat(KEY_TOTAL_TOKSEC, 0f)
        set(value) = sp.edit().putFloat(KEY_TOTAL_TOKSEC, value).apply()

    /** Resets every changeable setting to its default (keeps models, keys, history). */
    @Suppress("UNCHECKED_CAST")
    fun resetSettings() {
        val keepKeys = setOf(
            KEY_API_BASE, KEY_API_KEY, KEY_API_MODEL, KEY_MODELS, KEY_ACTIVE_MODEL,
            KEY_PERMS_ASKED, KEY_WHATS_NEW
        )
        val keep = sp.all.filterKeys { it in keepKeys || it.startsWith(KEY_CHAT_PREFIX) }
        sp.edit().clear().apply()
        val e = sp.edit()
        keep.forEach { (k, v) ->
            when (v) {
                is String -> e.putString(k, v)
                is Int -> e.putInt(k, v)
                is Long -> e.putLong(k, v)
                is Float -> e.putFloat(k, v)
                is Boolean -> e.putBoolean(k, v)
                is Set<*> -> e.putStringSet(k, v as Set<String>)
            }
        }
        e.apply()
    }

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
        private const val KEY_API_KEY_ENC = "api_key_enc"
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
        private const val KEY_OVERRIDE_PREFIX = "prompt_override_"
        private const val KEY_LAST_SPOKEN = "last_spoken_text"
        private const val KEY_QUICK_MODE = "quick_mode"
        private const val KEY_DRAFT_PREFIX = "draft_"
        private const val KEY_PITCH_PREFIX = "persona_pitch_"
        private const val KEY_RATE_PREFIX = "persona_rate_"
        private const val KEY_PERMS_ASKED = "permissions_asked"
        private const val KEY_ACTIVE_MODEL = "active_model_id"
        private const val KEY_NEURAL_VOICE = "neural_voice_enabled"
        private const val KEY_BG_LISTENING = "background_listening"
        private const val KEY_BG_PERSONA = "background_persona"
        private const val KEY_MODELS = "downloaded_models"
        private const val KEY_CHAT_PREFIX = "chat_history_"
        private const val KEY_AUTO_THREADS = "auto_threads"
        private const val KEY_AUTO_CONTEXT = "auto_context"
        private const val KEY_HISTORY_TURNS = "history_turns"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_FONT_SCALE = "chat_font_scale"
        private const val KEY_DEFAULT_PERSONA = "default_persona"
        private const val KEY_START_SCREEN = "start_screen"
        private const val KEY_SPEAK_TYPED = "speak_typed_replies"
        private const val KEY_LISTENING_BEEP = "listening_beep"
        private const val KEY_VOICE_PITCH = "voice_pitch"
        private const val KEY_AUTO_SCROLL = "auto_scroll"
        private const val KEY_WARMUP = "warmup_model"
        private const val KEY_GEN_TIMEOUT = "gen_timeout_sec"
        private const val KEY_HAPTICS = "haptics_enabled"
        private const val KEY_FORCE_HEAVY = "force_heavy_model"
        private const val KEY_WHATS_NEW = "whats_new_shown"
        private const val KEY_TOTAL_TOKENS = "total_tokens_generated"
        private const val KEY_TOTAL_REPLIES = "total_replies_generated"
        private const val KEY_TOTAL_TOKSEC = "total_toksec"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_MEMORIES = "user_memories"
        private const val KEY_CLOUD_PROVIDER = "cloud_provider"
        private const val KEY_CLOUD_MODEL = "cloud_model"
        private const val KEY_CHAT_LOCAL_ONLY = "chat_local_only"
        private const val KEY_LOCAL_FALLBACK = "local_fallback"
        private const val KEY_FAVORITES = "favorite_messages"
        private const val KEY_SELECTED_VOICE = "selected_voice_name"
        private const val KEY_UPDATE_CHECK_DAY = "update_check_day"
        private const val KEY_PENDING_DESTRUCTIVE = "pending_destructive"
        private const val KEY_CLOUD_MODELS = "cloud_models_cache"
        private const val KEY_CLOUD_MODELS_AT = "cloud_models_at"

        const val DEFAULT_API_BASE = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
    }
}
