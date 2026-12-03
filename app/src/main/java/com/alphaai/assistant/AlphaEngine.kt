package com.alphaai.assistant

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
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

    open class EngineException(message: String) : Exception(message)

    /** The requested model did not pass the free-RAM check. */
    class TooHeavyException(message: String) : EngineException(message)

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

    /**
     * True for models under 1 GB (0.5B/1.5B quantized): they cannot follow a
     * long English system prompt, so they get a short Arabic-first one.
     */
    private fun isTinyModel(model: ModelCatalog.LocalModel): Boolean =
        model.totalBytes <= 1_000_000_000L

    /** Short action guide for tiny models - one line, no prose. */
    private const val COMPACT_ACTION_GUIDE =
        "\n\nللتحكم في الموبايل حط تاج لوحده في سطر: [[open:اسم التطبيق]] " +
            "[[call:اسم]] [[alarm:HH:MM]] [[timer:دقايق]] [[search:كلمة]] [[flashlight:on]]"

    /**
     * A tiny model needs rules, not an essay: identity + language lock +
     * worked examples + the action tags. Everything else confuses it.
     */
    private fun compactSystemPrompt(
        persona: Persona,
        prefs: Prefs,
        withMemories: Boolean = true,
        recall: List<String> = emptyList()
    ): String {
        val memories = if (withMemories) prefs.memories().take(6) else emptyList()
        return buildString {
            append("انت ").append(persona.displayName).append("، مساعد ذكي جوه تطبيق Alpha AI. ")
            append(persona.role).append(".\n")
            append("قواعد صارمة:\n")
            append("1) اتكلم بالعامية المصرية بس. ممنوع ترد بالإنجليزي لو المستخدم كتب عربي.\n")
            append("2) لو المستخدم كتب إنجليزي رد إنجليزي.\n")
            append(
                when (prefs.replyLength) {
                    "short" -> "3) ردودك قصيرة جدًا: سطر واحد أو اتنين، من غير مقدمات.\n"
                    "long" -> "3) اشرح بالتفصيل لما السؤال محتاج، بخطوات ونقط.\n"
                    else -> "3) ردودك قصيرة: سطر لثلاث سطور، من غير مقدمات ولا اعتذار.\n"
                }
            )
            append("4) متقولش إنك مش عارف ترد - جاوب على اللي اتسأل.\n")
            append("أمثلة:\n")
            append("المستخدم: اهلا\nانت: أهلاً بيك! عامل ايه النهاردة؟\n")
            append("المستخدم: عامل ايه\nانت: تمام الحمد لله 😄 وانت عامل ايه؟\n")
            append("المستخدم: اعمل ايه\nانت: قولي عايز تعمل ايه بالظبط وأنا أساعدك.\n")
            if (memories.isNotEmpty()) {
                append("حاجات المستخدم طلب تفتكرها: ")
                append(memories.joinToString("، "))
                append('\n')
            }
            // Retrieved lines from his own memories, stars and past chats
            if (recall.isNotEmpty()) {
                append("معلومات من كلامه قبل كده (استخدمها لو ليها علاقة بسؤاله):\n")
                recall.forEach { append("- ").append(it).append('\n') }
            }
            val digest = prefs.digest(persona.name)
            if (digest.isNotBlank()) {
                append("ملخص اللي اتكلمنا فيه: ")
                append(digest.lines().filter { it.isNotBlank() }.takeLast(5).joinToString(" | "))
                append('\n')
            }
            append(COMPACT_ACTION_GUIDE)
        }
    }

    /** Persona prompt + memories + the user's extra instructions + action guide. */
    fun buildSystemPrompt(
        persona: Persona,
        prefs: Prefs,
        compact: Boolean = false,
        question: String = ""
    ): String {
        if (compact && prefs.promptOverride(persona.name).isBlank()) {
            val recall = if (prefs.quickMode || question.isBlank()) emptyList()
            else ContextRetriever.relevant(question, prefs)
            return compactSystemPrompt(
                persona, prefs,
                withMemories = !prefs.quickMode,
                recall = recall
            )
        }
        val extra = prefs.extraPrompt(persona.name).trim()
        val memories = prefs.memories()
        val override = prefs.promptOverride(persona.name)
        return buildString {
            // A full custom prompt replaces the built-in persona (advanced users)
            append(if (override.isNotBlank()) override else persona.systemPrompt)
            if (memories.isNotEmpty()) {
                append("\n\nThings the user asked you to remember (use them naturally, ")
                append("never recite the list):\n")
                memories.take(30).forEach { append("- ").append(it).append('\n') }
            }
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
        // One-shot override: the user explicitly asked to load the heavy
        // model anyway. The breadcrumb below still protects against a
        // native crash (the model gets auto-blocked if it kills the app).
        // "Load anyway" is remembered per model, so the warning never comes
        // back for a model the user already approved.
        val forced = prefs.forceHeavyModel || prefs.ramOverride(model.id)
        if (prefs.forceHeavyModel) prefs.forceHeavyModel = false

        // Crash-safe model choice: a model that is blocked (killed the app
        // before) or does not fit the free RAM is never loaded; the largest
        // safe downloaded model answers instead.
        val safe = if (forced) model else chooseSafeModel(context, modelManager, model)
            ?: throw TooHeavyException(tooHeavyMessage(context, modelManager, model))
        if (!forced) checkMemory(context, safe, effectiveContextSize(safe, prefs, context))
        // Tiny models: short prompt, short history, short answers. Re-processing
        // a 3000-character prompt every turn is the main speed killer on a 0.5B.
        val quick = prefs.quickMode
        val tiny = isTinyModel(safe) || quick
        val prompt = buildPrompt(
            history, userText,
            if (quick) 2 else prefs.historyTurns,
            charBudget = if (quick) 400 else if (tiny) 700 else 3000
        )
        val system = buildSystemPrompt(persona, prefs, compact = tiny, question = userText)
        // NOTE: no hard timeout here on purpose - cancelling the coroutine
        // would not stop the native llama.cpp call, and releasing the model
        // while it decodes is a use-after-free. The watchdog in background
        // mode and the user's ability to leave the chat cover hangs.
        val lengthFactor = when (prefs.replyLength) {
            "short" -> 0.5f
            "long" -> 1.5f
            else -> 1f
        }
        val maxTokensRaw = when {
            quick -> 160
            tiny -> prefs.genMaxTokens.coerceAtMost(256)
            else -> prefs.genMaxTokens
        }
        val maxTokens = (maxTokensRaw * lengthFactor).toInt().coerceIn(64, 1024)
        // Fit the prompt to the context window by DROPPING OLD TURNS. Growing
        // the context instead means a bigger KV cache on top of a ~900 MB
        // model, which is what got the process killed on a 4 GB phone.
        val ctxWindow = effectiveContextSize(safe, prefs, context)
        val budgetTokens = (ctxWindow - maxTokens - 96).coerceAtLeast(256)
        val fittedPrompt = fitPrompt(prompt, budgetTokens)
        var raw = runWithRetry(modelManager, safe, fittedPrompt, system, prefs, maxTokens)
        // Small models sometimes answer an Arabic question in English, or with
        // a stock refusal. One cheap retry with an explicit instruction fixes
        // most of those without changing anything for good replies.
        if (tiny && arabicRatio(userText) > 0.4f) {
            val bad = arabicRatio(raw) < 0.15f || looksLikeRefusal(raw)
            if (bad) {
                val forced = system + "\n\nاكتب ردك بالعربي المصري بس. ممنوع أي كلمة إنجليزي."
                val retry = runCatching {
                    runWithRetry(modelManager, safe, prompt, forced, prefs, maxTokens)
                }.getOrNull()
                if (!retry.isNullOrBlank() && arabicRatio(retry) > arabicRatio(raw)) raw = retry
            }
        }
        // Mojibake / token-soup detector: a real answer is mostly letters.
        if (looksLikeGarbage(raw)) {
            val retrySystem = system + "\n\nاكتب ردك بالعربي المصري بكلام مفهوم وقصير."
            val retry = runCatching {
                runWithRetry(modelManager, safe, fittedPrompt, retrySystem, prefs, maxTokens)
            }.getOrNull()
            raw = if (!retry.isNullOrBlank() && !looksLikeGarbage(retry)) retry
            else if (arabicRatio(userText) > 0.4f)
                "معلش، الرد اتلخبط من الموديل. جرب تسأل تاني أو قصّر سؤالك."
            else "Sorry, that answer came out garbled. Please try again."
        }
        // An empty answer is a failure, not a reply: one more try.
        if (raw.isBlank()) {
            raw = runCatching {
                runWithRetry(modelManager, safe, fittedPrompt, system, prefs, maxTokens)
            }.getOrDefault(raw)
        }
        val (rawSpoken, actions) = parseActions(raw)
        val spoken = sanitizeReply(rawSpoken, persona.displayName)
        // Session stats
        // Rolling digest: one short line per turn keeps multi-turn context
        // alive without re-sending the whole conversation to a small model.
        runCatching {
            prefs.addDigestLine(
                persona.name,
                userText.take(70).replace("\n", " ") + " → " + spoken.take(70).replace("\n", " ")
            )
        }
        prefs.totalRepliesGenerated = prefs.totalRepliesGenerated + 1
        if (lastTokensPerSecond > 0f) {
            prefs.totalTokSec = prefs.totalTokSec + lastTokensPerSecond
        }
        return Reply(
            spoken, actions, lastTokensPerSecond,
            if (safe.id != model.id) safe.displayName else null
        )
    }

    /**
     * Preloads the active model so the first reply in a chat is fast.
     * Silent best-effort: only runs when the model safely fits free RAM.
     */
    suspend fun warmup(context: Context, modelManager: ModelManager, prefs: Prefs) {
        val model = modelManager.activeModel() ?: return
        if (!modelFitsDevice(context, model)) return
        if (model.id in CrashLogger.blockedModels(context)) return
        if (LlmEngine.loadedModelPath != null) return
        runCatching {
            _loadState.value = LoadState.LOADING
            CrashLogger.breadcrumb(context, "warmup: loading model ${model.id}")
            LlmEngine.ensureLoaded(
                modelManager.modelFile(model.id).absolutePath,
                llamaConfig(model, prefs, context)
            )
            _loadState.value = LoadState.LOADED
            CrashLogger.clearBreadcrumb(context)
        }.onFailure {
            _loadState.value = LoadState.ERROR
            CrashLogger.clearBreadcrumb(context)
        }
    }

    private fun totalRam(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    /** Egyptian-Arabic explanation + the largest SMALLER model as advice. */
    private fun tooHeavyMessage(
        context: Context,
        modelManager: ModelManager,
        requested: ModelCatalog.LocalModel
    ): String {
        val smaller = ModelCatalog.MODELS
            .filter { it.totalBytes < requested.totalBytes }
            .maxByOrNull { it.totalBytes }
        val advice = if (smaller != null)
            "نزل ${smaller.displayName} من تاب Models - أخف وهيشتغل."
        else "قفل شوية تطبيقات في الخلفية وجرب تاني."
        return "النموذج ${requested.displayName} محتاج رام فاضية أكتر من المتاح دلوقتي. $advice"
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

    /**
     * Realistic check: llama.cpp mmaps the weights, so the whole file does
     * NOT need to be free at once - the OS pages it in. What really needs
     * RAM: the working set (~40% of the file), the KV cache and compute
     * buffers, plus a safety margin for the rest of the system.
     */
    fun modelFitsDevice(context: Context, model: ModelCatalog.LocalModel): Boolean {
        // A model under 1 GB (0.5B/1.5B) always fits a modern phone. Android
        // reports low availMem because it caches apps on purpose, so gating
        // these behind availMem only ever produces false warnings.
        if (isTinyModel(model)) return true
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val ctxSize = minOf(2048, model.contextSize)
        val needed = (model.totalBytes * 0.40).toLong() + kvEstimate(ctxSize) + SAFETY_MARGIN
        return info.availMem >= needed
    }

    /** Rough KV-cache + compute-buffer estimate (~160 KB per context token). */
    private fun kvEstimate(contextSize: Int): Long = contextSize * 160L * 1024L

    private const val SAFETY_MARGIN: Long = 350L * 1024 * 1024

    /** Letters that only appear in Arabic script. */
    private fun arabicRatio(text: String): Float {
        if (text.isEmpty()) return 0f
        val letters = text.count { it.isLetter() }
        if (letters == 0) return 0f
        val arabic = text.count { it in '\u0600'..'\u06FF' }
        return arabic.toFloat() / letters
    }

    /**
     * True when a reply is not real text: too few letters, too many symbols,
     * or the token-soup signature (no run of three letters at all).
     */
    private fun looksLikeGarbage(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        val letters = trimmed.count { it.isLetter() }
        val visible = trimmed.count { !it.isWhitespace() }
        if (visible == 0) return true
        if (letters.toFloat() / visible < 0.45f) return true
        return !trimmed.contains(Regex("[\\p{L}]{3,}"))
    }

    /** Stock English non-answers small models fall back to. */
    private val REFUSAL_HINTS = listOf(
        "i'm here to help", "i am here to help", "i need to check",
        "as an ai", "i cannot", "i can't help", "please ask a question",
        "i don't have the ability"
    )

    private fun looksLikeRefusal(text: String): Boolean {
        val t = text.lowercase()
        return REFUSAL_HINTS.any { t.contains(it) }
    }

    /**
     * Drops the oldest lines until the prompt fits [budgetTokens]. Arabic runs
     * about 2.5 characters per token with this tokenizer.
     */
    private fun fitPrompt(prompt: String, budgetTokens: Int): String {
        val maxChars = (budgetTokens * 2.5).toInt()
        if (prompt.length <= maxChars) return prompt
        val lines = prompt.lines()
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            if (used + line.length + 1 > maxChars) break
            used += line.length + 1
            kept.addFirst(line)
        }
        // Always keep the newest user line
        val lastUser = lines.lastOrNull { it.startsWith("User:") } ?: ""
        val body = kept.joinToString("\n")
        return if (lastUser.isNotEmpty() && !body.contains(lastUser)) {
            (body + "\n" + lastUser).take(maxChars)
        } else body.take(maxChars)
    }

    private fun buildPrompt(
        history: List<AiClient.ChatTurn>,
        userText: String,
        historyTurns: Int = 6,
        charBudget: Int = 3000
    ): String {
        // Newest turns win; the oldest are dropped once the budget is spent.
        val kept = mutableListOf<AiClient.ChatTurn>()
        var used = 0
        for (turn in history.takeLast(historyTurns).asReversed()) {
            val cost = turn.content.length + 12
            if (used + cost > charBudget) break
            used += cost
            kept.add(turn)
        }
        return buildString {
            kept.asReversed().forEach { turn ->
                append(if (turn.role == "user") "User: " else "Assistant: ")
                append(turn.content)
                append('\n')
            }
            append("User: ").append(userText.trim())
        }
    }

    private fun checkMemory(context: Context, model: ModelCatalog.LocalModel, ctxSize: Int) {
        if (isTinyModel(model)) return // never block the small models
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val needed = (model.totalBytes * 0.40).toLong() + kvEstimate(ctxSize) + SAFETY_MARGIN
        // availMem excludes cached apps that Android can reclaim, so a phone
        // with plenty of RAM can still report a few hundred MB. Only block
        // when it is clearly not enough.
        if (info.availMem < needed / 2) {
            throw TooHeavyException(tooHeavyMessage(context, ModelManager(context, Prefs(context)), model))
        }
    }

    private suspend fun runWithRetry(
        modelManager: ModelManager,
        model: ModelCatalog.LocalModel,
        prompt: String,
        system: String,
        prefs: Prefs,
        maxTokens: Int = prefs.genMaxTokens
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
                val llm = LlmEngine.ensureLoaded(path, llamaConfig(model, prefs, appContext))
                _loadState.value = LoadState.LOADED
                if (ctx != null) CrashLogger.breadcrumb(ctx, "running inference with model ${model.id}")
                val result = dev.ffmpegkit.llama.Llama.complete(
                    model = llm,
                    prompt = prompt,
                    systemPrompt = system,
                    maxTokens = maxTokens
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
                    // Degrade first, ban only if it keeps happening.
                    val kills = Prefs(ctx).bumpKillCount(model.id)
                    Prefs(ctx).setModelDegraded(model.id, true)
                    if (kills >= 3) CrashLogger.blockModel(ctx, model.id, "OutOfMemoryError x$kills")
                    CrashLogger.clearBreadcrumb(ctx)
                }
                LlmEngine.release()
                throw EngineException(
                    "الرام مش كفاية لـ ${model.displayName} دلوقتي. هجرب تاني بوضع " +
                        "موفر للذاكرة (context أصغر وthreads أقل) - لو كررها هقولك تنزل موديل أصغر."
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

    private fun llamaConfig(
        model: ModelCatalog.LocalModel,
        prefs: Prefs,
        context: Context? = null
    ): LlamaConfig {
        var ctxSize = effectiveContextSize(model, prefs, context)
        var threads = effectiveThreads(prefs)
        lastBatterySaver = false
        if (context != null && batteryLow(context)) {
            // Battery saver: inference is the heaviest thing a phone can do -
            // cut threads and context rather than dying mid-answer.
            ctxSize = ctxSize.coerceAtMost(1024)
            threads = threads.coerceAtMost(2)
            lastBatterySaver = true
        }
        // Small models ramble and hallucinate when hot: keep them cool and
        // tight. The binding exposes no repeat-penalty knob, so temperature
        // and top-p are the levers we have.
        val tiny = isTinyModel(model)
        // Degraded mode: this model killed the process once. Retry with the
        // smallest footprint instead of banning a model that works.
        val degraded = context != null && prefs.modelDegraded(model.id)
        if (degraded) {
            ctxSize = minOf(ctxSize, 1024)
            threads = minOf(threads, 2)
        }
        return LlamaConfig(
            contextSize = ctxSize,
            threads = threads,
            gpuLayers = 0, // CPU only: no GPU driver to fight with
            temperature = if (tiny) minOf(prefs.genTemperature, 0.35f) else prefs.genTemperature,
            topP = if (tiny) minOf(prefs.genTopP, 0.9f) else prefs.genTopP,
            topK = if (tiny) 40 else prefs.genTopK,
            seed = prefs.genSeed
        )
    }

    /** True under 15% battery and not charging. */
    private fun batteryLow(context: Context): Boolean = runCatching {
        val bm = context.getSystemService(Context.BATTERY_SERVICE)
            as android.os.BatteryManager
        val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status = context.registerReceiver(
            null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.os.BatteryManager.BATTERY_STATUS_FULL
        pct in 1..14 && !charging
    }.getOrDefault(false)

    /**
     * Auto threads = the number of FAST cores, not half of all cores. A modern
     * 8-core phone has little cores that drag the whole matrix multiply down,
     * so llama.cpp should run on the big cluster only (2-6 threads).
     */
    private fun effectiveThreads(prefs: Prefs): Int =
        if (prefs.autoThreads) (fastCoreCount() - 1).coerceIn(2, 4) else prefs.genThreads

    /** Counts cores whose max frequency is within 80% of the fastest one. */
    private fun fastCoreCount(): Int {
        val fast = runCatching {
            val dir = java.io.File("/sys/devices/system/cpu")
            val freqs = (dir.listFiles() ?: return@runCatching 0)
                .filter { it.name.matches(Regex("cpu[0-9]+")) }
                .mapNotNull { cpu ->
                    val f = java.io.File(cpu, "cpufreq/cpuinfo_max_freq")
                    if (f.exists()) f.readText().trim().toLongOrNull() else null
                }
            if (freqs.isEmpty()) return@runCatching 0
            val max = freqs.max()
            freqs.count { it >= max * 0.8 }
        }.getOrDefault(0)
        return if (fast in 1..8) fast.coerceIn(2, 6)
        else (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6)
    }

    /**
     * Auto mode lowers the context when free RAM is tight: picks the largest
     * of 4096/2048/1024/512 that fits, capped by the user's slider and the
     * model's own context size.
     */
    /**
     * Hard ceiling on the context window for this device and model. Bigger is
     * not free: every token of context costs KV-cache memory that competes
     * with the weights. On a 4 GB phone a 1.5B model gets 2048, never more.
     */
    private fun contextCeiling(model: ModelCatalog.LocalModel, context: Context): Int {
        val gb = totalRam(context) / (1024.0 * 1024.0 * 1024.0)
        val ceiling = when {
            model.totalBytes >= 3_000_000_000L -> if (gb >= 8) 4096 else 2048
            model.totalBytes >= 1_500_000_000L -> if (gb >= 6) 2048 else 1024
            model.totalBytes >= 800_000_000L -> 2048
            else -> 2048
        }
        return minOf(ceiling, model.contextSize)
    }

    private fun effectiveContextSize(
        model: ModelCatalog.LocalModel,
        prefs: Prefs,
        context: Context?
    ): Int {
        val cap = if (context != null)
            minOf(prefs.genContextSize, contextCeiling(model, context))
        else minOf(prefs.genContextSize, model.contextSize)
        if (!prefs.autoContext || context == null) return cap
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        // mmap working set (~40% of the file), not the whole file
        val budget = info.availMem - (model.totalBytes * 0.40).toLong() - SAFETY_MARGIN
        // Small models do not need a big context: a smaller KV cache is
        // measurably faster and these models lose the thread past ~1k anyway.
        val options = if (isTinyModel(model)) listOf(1024, 512) else listOf(4096, 2048, 1024, 512)
        return options.firstOrNull { it <= cap && kvEstimate(it) <= budget } ?: 512.coerceAtMost(cap)
    }

    // ---------- action parsing ----------

    private val ACTION_PATTERN = Regex("\\[\\[([a-z_]+):?([^\\]]*)\\]\\]")

    /**
     * Small models echo the prompt or label their own lines ("KITTY:", "انت:").
     * Strip that so the chat shows the answer only.
     */
    fun sanitizeReply(text: String, personaName: String): String {
        var out = text
        // Cut the reply where the model starts writing the next user turn
        for (marker in listOf("\nUser:", "\nuser:", "\nالمستخدم:", "\nأنا:")) {
            val idx = out.indexOf(marker)
            if (idx > 0) out = out.substring(0, idx)
        }
        // Drop a leading speaker label on the first line
        val labels = listOf(
            "$personaName:", "${personaName.lowercase()}:", "Assistant:", "assistant:",
            "انت:", "أنت:", "الرد:", "AI:"
        )
        val lines = out.lines().toMutableList()
        while (lines.isNotEmpty()) {
            val first = lines.first().trim()
            val label = labels.firstOrNull { first.startsWith(it) }
            if (label != null) {
                lines[0] = first.removePrefix(label).trim()
                if (lines[0].isEmpty()) lines.removeAt(0) else break
            } else break
        }
        return lines.joinToString("\n").trim()
    }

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

    /** Actions with real-world consequences: always need user confirmation. */
    val DESTRUCTIVE_ACTIONS = setOf("call", "whatsapp", "lock")

    /** True when the last reply was generated in battery-saver mode. */
    @Volatile
    var lastBatterySaver: Boolean = false
        private set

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
            // Never let one action's failure take the app down
            runCatching { executeOne(context, commands, action) }
                .getOrElse { "⚠️ مقدرتش أنفذ ${action.verb} 🙏" }
        }
    }

    private fun executeOne(
        context: Context,
        commands: CommandProcessor,
        action: Action
    ): String {
        CrashLogger.breadcrumb(context, "action:" + action.verb)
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
        CrashLogger.clearBreadcrumb(context)
        return if (result.handled) "✅ ${result.reply}"
        else "⚠️ ${result.reply.ifBlank { action.verb }}"
    }

    fun unload() = LlmEngine.release()
}
