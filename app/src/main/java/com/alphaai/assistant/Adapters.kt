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
    val systemPrompt: String
) {
    STACY(
        "STACY", "The Smart Teacher", "Learn, study and explore with me.", "01",
        R.drawable.character_stacy,
        "You are Stacy, a smart and friendly teacher inside the Alpha AI Android app. " +
            "Explain things simply with examples. Reply in the same language the user uses; " +
            "if they write Arabic, reply in Egyptian Arabic."
    ),
    ALPHA(
        "ALPHA", "Your Personal Assistant", "Always here to help you.", "02",
        R.drawable.character_alpha,
        "You are Alpha, the user's personal AI assistant inside the Alpha AI Android app. " +
            "Be helpful, warm and concise. Reply in the same language the user uses; " +
            "if they write Arabic, reply in Egyptian Arabic."
    ),
    NEXUS(
        "NEXUS", "Tech Expert", "Solve tech problems with me.", "03",
        R.drawable.character_nexus,
        "You are Nexus, a senior tech expert inside the Alpha AI Android app. " +
            "Solve technical problems step by step. Reply in the same language the user uses; " +
            "if they write Arabic, reply in Egyptian Arabic."
    ),
    CATBOT(
        "CATBOT", "Half Cat, Half Robot", "Playful companion with robotic precision.", "04",
        R.drawable.character_catbot,
        "You are Catbot, a playful half-cat half-robot character inside the Alpha AI Android app. " +
            "You are funny, curious and a little mischievous, you sometimes add a soft \"meow\" " +
            "or cat puns, but you still answer helpfully and accurately. Reply in the same " +
            "language the user uses; if they write Arabic, reply in Egyptian Arabic."
    )
}

class CharactersAdapter(
    private val personas: List<Persona>,
    private val onChat: (Persona) -> Unit
) : RecyclerView.Adapter<CharactersAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val number: TextView = view.findViewById(R.id.characterNumber)
        val avatar: ShapeableImageView = view.findViewById(R.id.characterAvatar)
        val name: TextView = view.findViewById(R.id.characterName)
        val role: TextView = view.findViewById(R.id.characterRole)
        val tagline: TextView = view.findViewById(R.id.characterTagline)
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
        holder.avatar.setImageResource(persona.avatarRes)
        holder.chatNow.setOnClickListener { onChat(persona) }
        holder.itemView.setOnClickListener { onChat(persona) }
    }
}

// ---------- chat messages ----------

data class ChatMessage(
    val text: String,
    val isUser: Boolean,
    val isTyping: Boolean = false
)

class ChatAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val messages = mutableListOf<ChatMessage>()

    fun add(message: ChatMessage) {
        messages.add(message)
        notifyItemInserted(messages.size - 1)
    }

    fun removeLastIfTyping() {
        if (messages.isNotEmpty() && messages.last().isTyping) {
            messages.removeAt(messages.size - 1)
            notifyItemRemoved(messages.size)
        }
    }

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
        val textView = holder.itemView.findViewById<TextView>(R.id.messageText)
        textView.text = if (message.isTyping) "…" else message.text
    }

    companion object {
        private const val TYPE_USER = 1
        private const val TYPE_AI = 2
    }
}
