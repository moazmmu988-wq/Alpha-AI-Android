package com.alphaai.assistant

import android.content.Context

/**
 * Opening a chat, typing into it, and stopping there.
 *
 * [compose] never taps send. The only send path in the app is [sendNow], and
 * it refuses to run unless [SendGate.sendTapAllowed] was set by the user's
 * approval button a moment earlier.
 */
object ComposeFlow {

    private val SEND_WORDS = listOf(
        "send", "send message", "إرسال", "ارسال", "ابعت", "أرسل", "ارسل", "إرسال الرسالة"
    )

    private val SEARCH_WORDS = listOf("بحث", "ابحث", "search", "Search")

    /** True when the label is a send button, not a normal control. */
    fun isSendTarget(target: String): Boolean {
        val t = target.trim().lowercase()
        if (t.isEmpty()) return false
        return SEND_WORDS.any { t == it || t.contains(it) }
    }

    /**
     * Opens [app], finds the conversation called [chat], types [text], and
     * stops. Ambiguity is a question, never a guess: two matches and nothing
     * is typed.
     */
    fun compose(context: Context, app: String, chat: String, text: String): String {
        if (app.isBlank()) return "قولي اسم التطبيق الأول: واتساب، تلجرام، رسايل…"
        if (chat.isBlank()) return "قولي اسم المحادثة اللي أكتب فيها."
        if (text.isBlank()) return "مفيش نص أكتبه."
        if (!AccessibilityController.canAct(context)) {
            return "⚠️ " + AccessibilityController.OFF_LINE_AR
        }
        val opened = CommandProcessor(context).process("افتح $app")
        if (!opened.handled) return "مش عارف أفتح $app."
        pause(1400)

        // Search for the conversation by name instead of scrolling a list
        val searchOpened = SEARCH_WORDS.any { label ->
            ScreenReader.tap(label).startsWith("دوست")
        }
        if (!searchOpened) {
            return "فتحت $app، بس مش لاقي خانة بحث. افتح المحادثة بنفسك وأنا أكتب فيها."
        }
        pause(500)
        ScreenReader.typeInto(chat, null, true)
        pause(1200)

        val screen = ScreenReader.snapshot()
        val hits = screen.lines()
            .map { it.trim() }
            .filter { it.contains(chat, ignoreCase = true) }
            .distinct()
        val nameOnly = hits.filter { it.length <= chat.length + 24 }
        if (nameOnly.isEmpty()) {
            return "مش لاقي محادثة اسمها \"$chat\" في $app. اتأكد من الاسم."
        }
        if (nameOnly.size > 1) {
            val options = nameOnly.take(4).joinToString(" / ")
            return "فيه أكتر من محادثة بالاسم ده ($options). أنهي واحدة بالظبط؟ مش هكتب لحد ما تحدد."
        }

        val opened2 = ScreenReader.tap(chat)
        if (!opened2.startsWith("دوست")) {
            return "لاقيت \"$chat\" بس مش قادر أفتحها. افتحها بنفسك وأنا أكتب."
        }
        pause(900)
        val typed = ScreenReader.typeInto(text, null, true)
        if (!typed.startsWith("كتبت")) {
            return "فتحت \"$chat\" بس مش لاقي خانة الكتابة. قولي وأنا أحاول تاني."
        }
        SendGate.park(app, chat, text)
        return "كتبت الرسالة في \"$chat\" على $app. مش هبعتها غير لما تدوس \"أبعتها\"."
    }

    /**
     * The real send. Guarded twice: the approval flag must be set, and the
     * model's own send tool never reaches this function.
     */
    fun sendNow(context: Context, draft: SendGate.Draft): String {
        if (!SendGate.sendTapAllowed) {
            AppLog.add("send", "sendNow refused: no approval")
            return "مش هبعت من غير تأكيدك."
        }
        if (!AccessibilityController.canAct(context)) {
            return "⚠️ " + AccessibilityController.OFF_LINE_AR
        }
        val labels = listOf("إرسال", "ارسال", "Send", "ابعت", "أرسل")
        val tapped = labels.any { label ->
            val line = ScreenReader.tap(label)
            line.startsWith("دوست")
        }
        SendGate.closeSendTap()
        return if (tapped) {
            AppLog.add("send", "sent to ${draft.chat} on ${draft.app}")
            "اتبعتت لـ \"${draft.chat}\" على ${draft.app} ✅"
        } else {
            "مش لاقي زرار الإرسال. افتح الشات والرسالة مكتوبة، ودوس إرسال بنفسك."
        }
    }

    private fun pause(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }
}
