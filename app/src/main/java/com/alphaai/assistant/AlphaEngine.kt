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
}
