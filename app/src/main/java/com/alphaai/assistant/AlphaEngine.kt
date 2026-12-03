package com.alphaai.assistant

import android.app.ActivityManager
import android.content.Context
import dev.ffmpegkit.llama.LlamaConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Alpha Engine - the app's on-device inference layer on top of llama.cpp.
 *
 * - Applies the model's own chat template through the native library, with
 *   the persona's system prompt in the proper system slot.
 * - Parses [[action:...]] blocks out of replies: actions are executed on the
 *   phone and never read aloud.
 * - Tracks load state, checks free RAM before loading, reports tokens/sec,
 *   and retries once after a failed run with a fresh model load.
 */
object AlphaEngine {

    enum class LoadState { UNLOADED, LOADING, LOADED, ERROR }

    private val _loadState = MutableStateFlow(LoadState.UNLOADED)
    val loadState: StateFlow<LoadState> = _loadState

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var lastTokensPerSecond: Float = 0f
        private set

    @Volatile
    var lastError: String? = null
        private set

    data class Reply(
        val spokenText: String,
        val actions: List<Action>,
        val tokensPerSecond: Float,
        /** Set when the requested model was unsafe and a smaller one answered. */
        val usedModelName: String? = null
    )

    data class Action(val verb: String, val arg: String)

    class EngineException(message: String) : Exception(message)

    /** Action instructions appended to every system prompt (never spoken). */
    private const val ACTION_GUIDE =
        "\n\nYou can control the user's phone. When the user asks for a phone " +
            "action, embed it in your reply as ONE of these tags on its own line " +
            "(the tag is executed and never read aloud):\n" +
            "[[open:AppName]] [[call:ContactName]] [[alarm:HH:MM]] [[timer:MINUTES]] " +
            "[[remind:task]] [[search:query]] [[flashlight:on]] [[flashlight:off]] " +
            "[[wifi]] [[bluetooth]] [[whatsapp:ContactName]] " +
            "[[back]] [[home]] [[recents]] [[notifications]] [[lock]] [[scroll_down]] [[scroll_up]]\n" +
            "Only use a tag when the user clearly wants the action. Keep the rest " +
            "of your reply short and natural."

    /** Persona prompt + the user's custom extra instructions + action guide. */
    fun buildSystemPrompt(persona: Persona, prefs: Prefs): String {
        val extra = prefs.extraPrompt(persona.name).trim()
        return buildString {
            append(persona.systemPrompt)
            if (extra.isNotEmpty()) {
                append("\n\nExtra instructions from the user (follow them without ")
                append("changing who you are): ").append(extra)
            }
            append(ACTION_GUIDE)
        }
    }

    /**
     * Runs one chat turn on-device. [history] is the recent turns (oldest
     * first); [userText] is the new message. Throws EngineException on
     * failure (after one automatic retry with a fresh model load).
     */
    suspend fun chat(
        context: Context,
        modelManager: ModelManager,
        model: ModelCatalog.LocalModel,
        history: List<AiClient.ChatTurn>,
        userText: String,
        persona: Persona,
        prefs: Prefs
    ): Reply {
        appContext = context.applicationContext
        // Crash-safe model choice: a model that is blocked (killed the app
        // before) or does not fit the free RAM is never loaded; the largest
        // safe downloaded model answers instead.
        val safe = chooseSafeModel(context, modelManager, model)
            ?: throw EngineException(
                "This model is too heavy for the free RAM right now and no " +
                    "smaller downloaded model is available. Download " +
                    "${ModelCatalog.recommendedFor(totalRam(context)).displayName} " +
                    "from the Models tab - it fits this phone."
            )
        checkMemory(context, safe, minOf(prefs.genContextSize, safe.contextSize))
        val prompt = buildPrompt(history, userText)
        val system = buildSystemPrompt(persona, prefs)
        val raw = runWithRetry(modelManager, safe, prompt, system, prefs)
        val (spoken, actions) = parseActions(raw)
        return Reply(
            spoken, actions, lastTokensPerSecond,
            if (safe.id != model.id) safe.displayName else null
        )
    }

    private fun totalRam(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    /**
     * The requested model if it is safe to load (not blocked, fits free
     * RAM), else the largest downloaded model that is safe, else null.
     */
    private fun chooseSafeModel(
        context: Context,
        modelManager: ModelManager,
        requested: ModelCatalog.LocalModel
    ): ModelCatalog.LocalModel? {
        val blocked = CrashLogger.blockedModels(context)
        if (requested.id !in blocked && modelFitsDevice(context, requested)) return requested
        return ModelCatalog.MODELS
            .filter { it.id != requested.id && it.id !in blocked }
            .filter { modelManager.isDownloaded(it.id) }
            .filter { modelFitsDevice(context, it) }
            .maxByOrNull { it.totalBytes }
    }

    /** Conservative check: model file + KV cache estimate + safety margin. */
    fun modelFitsDevice(context: Context, model: ModelCatalog.LocalModel): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.lowMemory) return false
        val ctxSize = minOf(2048, model.contextSize)
        val needed = model.totalBytes + kvEstimate(ctxSize) + SAFETY_MARGIN
        return info.availMem >= needed
    }

    /** Rough KV-cache + compute-buffer estimate (~160 KB per context token). */
    private fun kvEstimate(contextSize: Int): Long = contextSize * 160L * 1024L

    private const val SAFETY_MARGIN: Long = 550L * 1024 * 1024

    private fun buildPrompt(history: List<AiClient.ChatTurn>, userText: String): String =
        buildString {
            history.takeLast(6).forEach { turn ->
                append(if (turn.role == "user") "User: " else "Assistant: ")
                append(turn.content)
                append('\n')
            }
            append("User: ").append(userText.trim())
        }

    private fun checkMemory(context: Context, model: ModelCatalog.LocalModel, ctxSize: Int) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val needed = model.totalBytes + kvEstimate(ctxSize) + SAFETY_MARGIN
        if (info.lowMemory || info.availMem < needed) {
            throw EngineException(
                "Not enough free RAM (${ModelCatalog.formatSize(info.availMem)} free, " +
                    "about ${ModelCatalog.formatSize(needed)} needed for this model). " +
                    "Close other apps or use a smaller model from the Models tab."
            )
        }
    }

    private suspend fun runWithRetry(
        modelManager: ModelManager,
        model: ModelCatalog.LocalModel,
        prompt: String,
        system: String,
        prefs: Prefs
    ): String {
        val path = modelManager.modelFile(model.id).absolutePath
        var attempt = 0
        var lastFailure: Exception? = null
        while (attempt < 2) {
            attempt++
            val ctx = appContext
            if (ctx != null) {
                // Native crashes skip every catch; this breadcrumb is the only
                // evidence left for the next launch.
                CrashLogger.breadcrumb(
                    ctx,
                    "loading model ${model.id} (${model.displayName}, " +
                        "${ModelCatalog.formatSize(model.totalBytes)}), attempt $attempt"
                )
            }
            try {
                _loadState.value = LoadState.LOADING
                val llm = LlmEngine.ensureLoaded(path, llamaConfig(model, prefs))
                _loadState.value = LoadState.LOADED
                if (ctx != null) CrashLogger.breadcrumb(ctx, "running inference with model ${model.id}")
                val result = dev.ffmpegkit.llama.Llama.complete(
                    model = llm,
                    prompt = prompt,
                    systemPrompt = system,
                    maxTokens = prefs.genMaxTokens
                )
                lastTokensPerSecond = result.tokensPerSecond
                lastError = null
                if (ctx != null) CrashLogger.clearBreadcrumb(ctx)
                return result.text.trim()
            } catch (e: OutOfMemoryError) {
                lastFailure = EngineException("out of memory")
                lastError = "out of memory"
                _loadState.value = LoadState.ERROR
                if (ctx != null) {
                    CrashLogger.blockModel(ctx, model.id, "OutOfMemoryError during load/run")
                    CrashLogger.clearBreadcrumb(ctx)
                }
                LlmEngine.release()
                throw EngineException(
                    "Not enough memory for ${model.displayName} - it has been " +
                        "blocked automatically. Use a smaller model from the Models tab."
                )
            } catch (e: Exception) {
                lastFailure = e
                lastError = e.message
                _loadState.value = LoadState.ERROR
                LlmEngine.release() // fresh load on retry
            }
        }
        if (appContext != null) CrashLogger.clearBreadcrumb(appContext!!)
        throw EngineException(lastFailure?.message ?: "inference failed")
    }

    private fun llamaConfig(model: ModelCatalog.LocalModel, prefs: Prefs): LlamaConfig =
        LlamaConfig(
            contextSize = minOf(prefs.genContextSize, model.contextSize),
            threads = prefs.genThreads,
            temperature = prefs.genTemperature,
            topP = prefs.genTopP,
            topK = prefs.genTopK,
            seed = prefs.genSeed
        )

    // ---------- action parsing ----------

    private val ACTION_PATTERN = Regex("\\[\\[([a-z_]+):?([^\\]]*)\\]\\]")

    /** Splits a raw model reply into speakable text and phone actions. */
    fun parseActions(raw: String): Pair<String, List<Action>> {
        val actions = mutableListOf<Action>()
        val spoken = ACTION_PATTERN.replace(raw) { match ->
            val verb = match.groupValues[1].trim().lowercase()
            val arg = match.groupValues[2].trim()
            if (verb in KNOWN_ACTIONS) actions.add(Action(verb, arg))
            ""
        }
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        return spoken to actions
    }

    private val KNOWN_ACTIONS = setOf(
        "open", "call", "alarm", "timer", "remind", "search",
        "flashlight", "wifi", "bluetooth", "whatsapp",
        "back", "home", "recents", "notifications", "lock",
        "scroll_down", "scroll_up"
    )

    /** Executes parsed actions; returns a short Egyptian status line each. */
    fun executeActions(context: Context, actions: List<Action>): List<String> {
        val commands = CommandProcessor(context)
        return actions.map { action ->
            val commandText = when (action.verb) {
                "open" -> "open ${action.arg}"
                "call" -> "call ${action.arg}"
                "alarm" -> "set alarm ${action.arg}"
                "timer" -> "set timer ${action.arg}"
                "remind" -> "remind me ${action.arg}"
                "search" -> "search for ${action.arg}"
                "flashlight" -> "flashlight ${action.arg}"
                "wifi" -> "wifi"
                "bluetooth" -> "bluetooth"
                "whatsapp" -> "whatsapp ${action.arg}"
                "back" -> "go back"
                "home" -> "go home"
                "recents" -> "recent apps"
                "notifications" -> "open notifications"
                "lock" -> "lock the phone"
                "scroll_down" -> "scroll down"
                "scroll_up" -> "scroll up"
                else -> action.verb
            }
            val result = commands.process(commandText)
            if (result.handled) "✅ ${result.reply}" else "⚠️ ${result.reply.ifBlank { action.verb }}"
        }
    }

    fun unload() = LlmEngine.release()
}
