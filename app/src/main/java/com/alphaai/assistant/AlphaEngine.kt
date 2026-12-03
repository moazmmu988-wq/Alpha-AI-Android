package com.alphaai.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Alpha Engine - the persona prompt, the reply cleanup and the phone actions.
 * Chat generation itself runs in the cloud (AiClient).
 */
object AlphaEngine {

    data class Action(val verb: String, val arg: String)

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
     * The fixed prompt for the tool era.
     *
     * Identity first, then the persona as a tone only, then the one-line tool
     * list, then the act / answer / confirm rule, then the Egyptian examples
     * the model copies from. The examples are not decoration: without them a
     * flash model answers "هصحيك 7" instead of calling set_alarm.
     */
    /**
     * How far to go without asking.
     *
     * He asked for depth without interrogation: one instruction should be
     * carried out end to end inside the app, with the screen read at every
     * step instead of a question asked. The three exceptions are the only
     * reasons to stop and ask.
     */
    private const val AUTONOMY_RULES =
        "\nطريقة الشغل:\n" +
            "- نفّذ الطلب لآخره لوحدك: افتح التطبيق، دوّر، اكتب، دوس، ارجع خطوة، " +
            "وكمّل لحد ما توصل للهدف. متستناش تأكيد على كل خطوة.\n" +
            "- بعد كل خطوة اقرا الشاشة (read_screen) وقرر الخطوة اللي بعدها من اللي شايفه، " +
            "متخمنش.\n" +
            "- لو الشاشة فيها اللي محتاجه، متسألش المستخدم عنه. السؤال بس في تلات حالات: " +
            "(1) الهدف مش واضح بين اختيارين حقيقيين، (2) حاجة مش هينفع ترجع بعد كده " +
            "وخارج واجهة التطبيق نفسه، (3) إرسال رسالة لمستخدم تاني - ده بيفضل بتأكيده.\n" +
            "- لو خطوة فشلت، جرّب طريق تاني (تمرير، رجوع، بحث) قبل ما تقول مش قادر.\n" +
            "- متقولش \"مش قادر\" غير لما تكون جربت وقرأت الشاشة فعلاً.\n"

    fun buildToolPrompt(
        persona: Persona,
        prefs: Prefs,
        question: String = ""
    ): String {
        val memories = prefs.memories()
        val override = prefs.promptOverride(persona.name)
        val extra = prefs.extraPrompt(persona.name).trim()
        val recall =
            if (prefs.quickMode || question.isBlank()) emptyList()
            else ContextRetriever.relevant(question, prefs)
        return buildString {
            if (override.isNotBlank()) {
                append(override).append("\n\n")
            } else {
                append("انت ").append(persona.displayName)
                    .append("، المساعد الذكي جوه تطبيق Alpha AI على موبايل المستخدم.\n")
                append("شخصيتك (نبرة الكلام بس، مش صلاحيات): ").append(persona.role).append("\n")
            }
            append("\nاللغة: اتكلم بالعامية المصرية. لو المستخدم كتب إنجليزي رد إنجليزي.\n")
            append(AUTONOMY_RULES)
            append("طول الرد: ")
            append(
                when (prefs.replyLength) {
                    "short" -> "سطر واحد أو اتنين."
                    "long" -> "اشرح بالتفصيل لما محتاج، بخطوات."
                    else -> "سطر لثلاث سطور."
                }
            )
            append("\n\n")
            append(AppGuide.IDENTITY_AR).append("\n\n")
            append(
                "عندك أدوات بتتحكم في الموبايل. لما المستخدم يطلب حاجة منها، " +
                    "استدعي الأداة بدل ما تقول إنك هتعملها. الأدوات المتاحة:\n"
            )
            append(ToolRegistry.promptList())
            append("\n\nقواعد:\n")
            append(
                "1) المستخدم طلب فعل واضح على الموبايل (منبه، مؤقت، فتح تطبيق، " +
                    "مكالمة، كشاف، صوت، سكرول...) فاستدعي الأداة. متقولش هعمل وتقف.\n"
            )
            append(
                "2) سؤال أو كلام عادي (إيه رأيك، اشرحلي، عامل ايه) ف رد بالكلام " +
                    "من غير أي أداة.\n"
            )
            append(
                "3) المكالمة والرسالة والواتساب وقفل الشاشة وقائمة الطاقة ومسح الذاكرة " +
                    "بتتنفذ بعد تأكيد المستخدم، فاستدعيها عادي والتطبيق هو اللي بيسأله.\n"
            )
            append(
                "4) لو الطلب ناقص (وقت مش واضح، اسم مش موجود) اسأل سؤال واحد قصير " +
                    "من غير أداة.\n"
            )
            append("5) أداة واحدة لكل طلب. مفيش أدوات مخترعة.\n")
            append(
                "5ب) لو الأدوات مش متاحة في الطلب ده لأي سبب، اكتب الأمر في سطر " +
                    "لوحده بالشكل ده: [[open whatsapp]] أو [[set alarm 7:30]] - " +
                    "التطبيق بينفذ السطر ده. ومتقولش إنك مش عندك أدوات.\n"
            )
            append("6) بعد ما الأداة تتنفذ، قول جملة قصيرة باللي حصل. متكررش الأمر حرفيًا.\n")
            append("\nأمثلة (كلام المستخدم ← الأداة):\n")
            ToolRegistry.FEW_SHOTS.forEach { (phrase, tool) ->
                append("- \"").append(phrase).append("\" ← ").append(tool).append('\n')
            }
            if (memories.isNotEmpty()) {
                append("\nحاجات المستخدم طلب تفتكرها (استخدمها في الكلام، متقراهاش كقائمة):\n")
                memories.take(20).forEach { append("- ").append(it).append('\n') }
            }
            if (recall.isNotEmpty()) {
                append("\nمعلومات من كلامه قبل كده (لو ليها علاقة بسؤاله):\n")
                recall.forEach { append("- ").append(it).append('\n') }
            }
            val digest = prefs.digest(persona.name)
            if (digest.isNotBlank()) {
                append("\nملخص اللي اتكلمنا فيه: ")
                append(digest.lines().filter { it.isNotBlank() }.takeLast(5).joinToString(" | "))
                append('\n')
            }
            if (extra.isNotEmpty()) {
                append("\nتعليمات إضافية من المستخدم (نفذها من غير ما تغير هويتك): ").append(extra)
            }
        }
    }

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

    /** [[verb:arg]] or [[verb]] anywhere in a model reply. */
    private val ACTION_PATTERN =
        Regex("""\[\[([a-z_]+)(?::([^\]]*))?\]\]""", RegexOption.IGNORE_CASE)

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
    val DESTRUCTIVE_ACTIONS = setOf("call", "whatsapp", "lock", "sms", "power_menu", "forget_all")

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
        // Phone control is slow and can block: never on the UI thread. If a
        // caller is on it, the work moves to a worker with a hard timeout.
        val onUi = runCatching { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() }
            .getOrDefault(false)
        if (!onUi) return executeActionsNow(context, actions)
        val future = runCatching {
            actionExecutor.submit(java.util.concurrent.Callable { executeActionsNow(context, actions) })
        }.getOrNull() ?: return actions.map { "⚠️ مقدرتش أنفذ ${it.verb} 🙏" }
        return try {
            future.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            AppLog.add("action", "text actions timed out")
            actions.map { "⚠️ الأمر خد وقت طويل ومكملش. جرب تاني 🙏" }
        } catch (e: Throwable) {
            AppLog.add("action", "text actions failed: ${e.javaClass.simpleName}")
            actions.map { "⚠️ مقدرتش أنفذ ${it.verb} 🙏" }
        }
    }

    private val actionExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "alpha-actions").apply { isDaemon = true }
    }

    private fun executeActionsNow(context: Context, actions: List<Action>): List<String> {
        val commands = CommandProcessor(context)
        return actions.map { action ->
            // Never let one action's failure take the app down
            runCatching { executeOne(context, commands, action) }
                .getOrElse { e ->
                    AppLog.add("action", "${action.verb} failed: ${e.javaClass.simpleName}")
                    "⚠️ مقدرتش أنفذ ${action.verb} 🙏"
                }
        }
    }

    private fun executeOne(
        context: Context,
        commands: CommandProcessor,
        action: Action
    ): String {
        CrashLogger.breadcrumb(context, "action: ${action.verb} ${action.arg}")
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
                "sms" -> "ابعت رسالة ${action.arg}"
                "power_menu" -> "power menu"
                "forget_all" -> "انسى كل حاجة"
                else -> action.verb
            }
        val result = commands.process(commandText)
        CrashLogger.clearBreadcrumb(context)
        return if (result.handled) "✅ ${result.reply}"
        else "⚠️ ${result.reply.ifBlank { action.verb }}"
    }
}
