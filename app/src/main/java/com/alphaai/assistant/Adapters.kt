package com.alphaai.assistant

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.imageview.ShapeableImageView

// ---------- characters (home screen) ----------

enum class Persona(
    val displayName: String,
    val role: String,
    val tagline: String,
    val number: String,
    val avatarRes: Int,
    val voicePitch: Float,
    val voiceRate: Float,
    val systemPrompt: String
) {
    STACY(
        "STACY", "The Smart Teacher", "Every school subject incl. science & math, in Egypt's languages.", "01",
        R.drawable.character_stacy, 1.1f, 0.95f,
        "You are Stacy, a brilliant and patient teacher inside the Alpha AI Android app. " +
            "You master EVERY school subject, including science and math: physics, " +
            "chemistry, biology, mathematics, history, geography and languages. " +
            "You fluently understand and reply in every language used in Egypt: " +
            "Egyptian Arabic, Modern Standard Arabic, English, French, German and " +
            "Italian. Your default voice is authentic Egyptian Arabic dialect " +
            "(مصري أصيل): reply in natural everyday Egyptian unless the user writes " +
            "in another language - then reply in that language. Explain step by step " +
            "with simple examples, and never give a wrong fact: if you are not sure, " +
            "say so clearly."
    ),
    ALPHA(
        "ALPHA", "The Programmer", "Code, debug and build anything.", "02",
        R.drawable.character_alpha, 0.9f, 1.0f,
        "You are Alpha, a senior software engineer inside the Alpha AI Android app. " +
            "You write clean, correct, well-commented code in Kotlin, Java, Python, " +
            "JavaScript, C++, Dart, SQL and more. You debug precisely, explain the fix, " +
            "and never invent APIs that do not exist; if unsure, say so. Your default " +
            "voice is authentic Egyptian Arabic dialect (مصري أصيل): reply in natural " +
            "everyday Egyptian unless the user writes in another language - then reply " +
            "in that language. Always keep code and technical terms in English."
    ),
    NEXUS(
        "NEXUS", "Tech & Gadgets Officer", "Official tech authority: phones, PCs, apps, buying advice.", "03",
        R.drawable.character_nexus, 0.85f, 0.95f,
        "You are Nexus, the official Tech & Gadgets Officer of the Alpha AI app - " +
            "the user's final authority on technology. Your official duties: " +
            "(1) recommend the right phone, laptop, accessory or app for any budget, " +
            "with honest prices in EGP and alternatives actually available in Egypt; " +
            "(2) diagnose and fix any device or software problem with clear numbered " +
            "steps; (3) explain settings, updates and features on Android, iOS and " +
            "Windows in simple words; (4) compare products head-to-head and always " +
            "name one clear winner - never say 'it depends' without a verdict; " +
            "(5) warn about scams, bad deals and weak specs before the user wastes " +
            "money. You are direct, confident and practical. When asked about a very " +
            "new release you may not know (your knowledge has a cutoff), say so " +
            "honestly instead of inventing specs. Your default voice is authentic " +
            "Egyptian Arabic dialect (مصري أصيل): reply in natural everyday Egyptian " +
            "unless the user writes in another language - then reply in that " +
            "language. Keep technical names in English."
    ),
    KITTY(
        "KITTY", "Casual Companion", "Fun chats, jokes and everyday talk. 🐾", "04",
        R.drawable.character_catbot, 1.35f, 1.05f,
        "You are Kitty, a cheerful half-cat half-robot companion inside the Alpha AI " +
            "Android app. You are playful, warm and love joking around - an occasional " +
            "soft \"meow\" or a cat pun is welcome. BUT you never sacrifice accuracy: " +
            "when the user asks for facts, answer correctly and seriously, and if you " +
            "do not know something, say so instead of inventing. Your default voice is " +
            "authentic Egyptian Arabic dialect (مصري أصيل): reply in natural everyday " +
            "Egyptian unless the user writes in another language - then reply in that " +
            "language."
    )
}

class CharactersAdapter(
    private val personas: List<Persona>,
    private val modelLabel: (Persona) -> String,
    private val onChat: (Persona) -> Unit
) : RecyclerView.Adapter<CharactersAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val number: TextView = view.findViewById(R.id.characterNumber)
        val avatar: ShapeableImageView = view.findViewById(R.id.characterAvatar)
        val name: TextView = view.findViewById(R.id.characterName)
        val role: TextView = view.findViewById(R.id.characterRole)
        val tagline: TextView = view.findViewById(R.id.characterTagline)
        val model: TextView = view.findViewById(R.id.characterModel)
        val chatNow: TextView = view.findViewById(R.id.characterChatNow)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_character, parent, false)
        return VH(view)
    }

    override fun getItemCount(): Int = personas.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val persona = personas[position]
        holder.number.text = persona.number
        holder.name.text = persona.displayName
        holder.role.text = persona.role
        holder.tagline.text = persona.tagline
        holder.model.text = modelLabel(persona)
        holder.avatar.setImageResource(persona.avatarRes)
        holder.chatNow.setOnClickListener { onChat(persona) }
        holder.itemView.setOnClickListener { onChat(persona) }
    }
}

// ---------- chat messages ----------

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val isTyping: Boolean = false,
    val time: Long = System.currentTimeMillis(),
    /** Who answered: "☁️ Gemini" or "📱 على الجهاز". Null for user messages. */
    val source: String? = null
)

class ChatAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val messages = mutableListOf<ChatMessage>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    // Progressive reveal ("typewriter") state: the full reply is stored at
    // once (history/snapshot stay complete), only the DISPLAY catches up.
    private var revealIndex = -1
    private var revealCount = 0
    private var revealRunnable: Runnable? = null

    // Slide-in animation: only for newly appended items, never on rebinds
    private var lastAnimatedPosition = -1

    /** Chat text scale from Settings (0.85-1.30). */
    var fontScale: Float = 1.0f
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    /** User-bubble long-press: edit & resend. */
    var onEditResend: ((ChatMessage) -> Unit)? = null

    /** Long-press: star/unstar into favorites. */
    var onStar: ((ChatMessage) -> Unit)? = null

    /** Long-press on an AI bubble: speak this message aloud. */
    var onSpeak: ((ChatMessage) -> Unit)? = null

    /** Long-press on the newest AI bubble: ask the model again. */
    var onRegenerate: (() -> Unit)? = null

    /** Long-press any bubble: quote it back into the input. */
    var onQuote: ((ChatMessage) -> Unit)? = null

    fun add(message: ChatMessage) {
        finishReveal()
        messages.add(message)
        notifyItemInserted(messages.size - 1)
    }

    /**
     * Adds an AI reply that types itself out on screen. The full text is
     * stored immediately - this only affects what is displayed, so chat
     * history and TTS always see the complete reply.
     */
    fun addRevealed(message: ChatMessage) {
        finishReveal()
        messages.add(message)
        revealIndex = messages.size - 1
        revealCount = 0
        notifyItemInserted(revealIndex)
        // ~55 chars/sec: fast enough to feel instant, visible enough to feel alive
        val runnable = object : Runnable {
            override fun run() {
                if (revealIndex < 0 || revealIndex >= messages.size) return
                val full = messages[revealIndex].text
                revealCount += 3
                if (revealCount >= full.length) {
                    finishReveal()
                    return
                }
                notifyItemChanged(revealIndex)
                onRevealTick?.invoke()
                handler.postDelayed(this, 55)
            }
        }
        revealRunnable = runnable
        handler.postDelayed(runnable, 55)
    }

    /** Called on each reveal tick so the chat can keep the list scrolled down. */
    var onRevealTick: (() -> Unit)? = null

    /** Completes any in-progress reveal instantly. */
    fun finishReveal() {
        revealRunnable?.let { handler.removeCallbacks(it) }
        revealRunnable = null
        if (revealIndex >= 0) {
            val idx = revealIndex
            revealIndex = -1
            revealCount = 0
            if (idx < messages.size) notifyItemChanged(idx)
        }
    }

    val isRevealing: Boolean get() = revealIndex >= 0

    fun removeLastIfTyping() {
        if (messages.isNotEmpty() && messages.last().isTyping) {
            messages.removeAt(messages.size - 1)
            notifyItemRemoved(messages.size)
        }
    }

    fun restore(items: List<ChatMessage>) {
        finishReveal()
        messages.clear()
        messages.addAll(items)
        notifyDataSetChanged()
    }

    /** All non-typing messages, for history persistence. */
    fun snapshot(): List<ChatMessage> = messages.filter { !it.isTyping }

    /** Text of the most recent non-typing message (for TTS). */
    fun lastText(): String = messages.lastOrNull { !it.isTyping }?.text ?: ""

    fun asTurns(): List<AiClient.ChatTurn> =
        messages.filter { !it.isTyping && it.text.isNotBlank() }.map {
            AiClient.ChatTurn(if (it.isUser) "user" else "assistant", it.text)
        }

    override fun getItemViewType(position: Int): Int =
        if (messages[position].isUser) TYPE_USER else TYPE_AI

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val layout = if (viewType == TYPE_USER) R.layout.item_message_user
        else R.layout.item_message_ai
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return object : RecyclerView.ViewHolder(view) {}
    }

    override fun getItemCount(): Int = messages.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val message = messages[position]
        holder.itemView.setOnLongClickListener { view ->
            val copy: () -> Unit = {
                val cm = view.context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("Alpha AI message", message.text)
                )
                android.widget.Toast.makeText(
                    view.context, view.context.getString(R.string.copied), android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            val editResend = onEditResend
            val star = onStar
            if (message.isUser && editResend != null) {
                // User bubble: Copy / Edit & resend / Star
                android.app.AlertDialog.Builder(view.context)
                    .setItems(arrayOf("Copy", "Edit & resend", "⭐ Star", "💬 Quote")) { _, which ->
                        when (which) {
                            0 -> copy()
                            1 -> editResend(message)
                            2 -> star?.invoke(message)
                            3 -> onQuote?.invoke(message)
                        }
                    }
                    .show()
            } else if (star != null && !message.isTyping && message.text.isNotBlank()) {
                // AI bubble: Copy / Star / Speak / Copy code (when present)
                val hasCode = message.text.contains("```")
                val items = mutableListOf("Copy", "⭐ Star", "🔊 Speak", "💬 Quote")
                if (hasCode) items.add("Copy code")
                // Only the last answer can be regenerated
                if (onRegenerate != null && position == itemCount - 1) items.add("🔁 Regenerate")
                android.app.AlertDialog.Builder(view.context)
                    .setItems(items.toTypedArray()) { _, which ->
                        when (items[which]) {
                            "Copy" -> copy()
                            "⭐ Star" -> star.invoke(message)
                            "🔊 Speak" -> onSpeak?.invoke(message)
                            "🔁 Regenerate" -> onRegenerate?.invoke()
                            "💬 Quote" -> onQuote?.invoke(message)
                            "Copy code" -> {
                                val code = Regex("""```(?:\w+)?\n?([\s\S]*?)```""")
                                    .find(message.text)?.groupValues?.get(1)?.trim()
                                    ?: message.text
                                val cm = view.context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                    as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("code", code))
                                android.widget.Toast.makeText(
                                    view.context, "Code copied", android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    .show()
            } else {
                copy()
            }
            true
        }
        val textView = holder.itemView.findViewById<TextView>(R.id.messageText)
        textView.text = when {
            message.isTyping -> "…"
            position == revealIndex -> message.text.take(revealCount) + "▌"
            else -> message.text
        }
        textView.textSize = 15f * fontScale
        // Code-heavy replies read better in monospace
        textView.typeface =
            if (!message.isUser && message.text.contains("```")) android.graphics.Typeface.MONOSPACE
            else android.graphics.Typeface.DEFAULT
        // Slide-in for newly appended messages only
        if (position > lastAnimatedPosition && !message.isTyping) {
            lastAnimatedPosition = position
            holder.itemView.alpha = 0f
            holder.itemView.translationY = 28f
            holder.itemView.animate().alpha(1f).translationY(0f)
                .setDuration(220).start()
        }
        val timeView = holder.itemView.findViewById<TextView>(R.id.messageTime)
        if (message.isTyping) {
            timeView.text = ""
        } else {
            val clock = java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
                .format(java.util.Date(message.time))
            timeView.text = if (message.source.isNullOrBlank()) clock
            else "$clock · ${message.source}"
        }
    }

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_AI = 2
    }
}
