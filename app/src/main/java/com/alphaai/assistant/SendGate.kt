package com.alphaai.assistant

/**
 * The one door between a drafted message and a real send.
 *
 * The model can only park a draft here; nothing in this file can send it. The
 * tap on the send button is performed by the chat screen's approval button,
 * which is the only caller of [allowSendTap]. So "the model will remember to
 * ask" is not what enforces the gate - the code is.
 */
object SendGate {

    data class Draft(
        val app: String,
        val chat: String,
        val text: String,
        val createdAt: Long
    )

    @Volatile
    private var draft: Draft? = null

    /** True only for the seconds right after he taps "أبعتها". */
    @Volatile
    var sendTapAllowed: Boolean = false
        private set

    /** When the card appeared; a spoken "yes" only counts inside the window. */
    @Volatile
    private var shownAt = 0L

    fun markShown() {
        shownAt = System.currentTimeMillis()
    }

    /** True while a card is on screen and still inside [windowMs]. */
    fun isOpen(windowMs: Long): Boolean {
        if (draft == null) return false
        if (shownAt <= 0L) return false
        return System.currentTimeMillis() - shownAt <= windowMs
    }

    /** The chat screen listens here to show the confirmation card. */
    @Volatile
    var onPending: ((Draft) -> Unit)? = null

    fun pending(): Draft? = draft

    /**
     * Parks a draft and tells the model it is waiting. The reply deliberately
     * does not say "sent": nothing has been sent at this point.
     */
    fun park(app: String, chat: String, text: String): String {
        if (text.isBlank()) return "مفيش نص أكتبه."
        if (chat.isBlank()) return "قولي المحادثة اللي أكتب فيها."
        val item = Draft(
            app = app.ifBlank { "التطبيق" },
            chat = chat,
            text = text,
            createdAt = System.currentTimeMillis()
        )
        draft = item
        sendTapAllowed = false
        runCatching { onPending?.invoke(item) }
        return "الرسالة جاهزة في \"$chat\" على ${item.app}. مستني تأكيد المستخدم في التطبيق قبل أي إرسال."
    }

    fun allowSendTap() {
        sendTapAllowed = true
    }

    /** Closes the gate again the moment the one allowed tap has happened. */
    fun closeSendTap() {
        sendTapAllowed = false
    }

    /** Called once the user decided, so a draft can never be reused. */
    fun clear(): Draft? {
        val item = draft
        draft = null
        sendTapAllowed = false
        return item
    }
}
