package com.alphaai.assistant

/**
 * Lightweight retrieval over what the app already knows about the user:
 * saved memories, starred messages and the stored chats of every character.
 * No embeddings and no extra model - a 1.5B model cannot be handed a whole
 * history, so the point is to give it the few lines that actually match the
 * question. Everything runs on-device and never leaves the phone.
 */
object ContextRetriever {

    private val AR_STOP = setOf(
        "عايز", "عاوز", "ممكن", "ازاي", "إزاي", "ايه", "إيه", "ليه", "فين", "امتى",
        "هو", "هي", "انا", "أنا", "انت", "أنت", "على", "علي", "في", "من", "عن",
        "ده", "دي", "دا", "اللي", "مش", "بس", "كمان", "قولي", "قوللي", "تاني"
    )
    private val EN_STOP = setOf(
        "the", "and", "for", "with", "what", "how", "why", "when", "where", "can",
        "you", "please", "tell", "about", "this", "that", "from", "have", "does"
    )

    private fun tokens(text: String): Set<String> =
        text.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length > 2 && it !in AR_STOP && it !in EN_STOP }
            .toSet()

    private data class Hit(val score: Int, val text: String)

    /** Up to [limit] short snippets that match [question]. */
    fun relevant(question: String, prefs: Prefs, limit: Int = 3): List<String> {
        val q = tokens(question)
        if (q.isEmpty()) return emptyList()
        val hits = mutableListOf<Hit>()

        prefs.memories().forEach { memory ->
            val score = tokens(memory).count { it in q }
            if (score > 0) hits.add(Hit(score + 3, "فاتكر: $memory"))
        }
        // Starred messages are stored as "persona|u|text"
        prefs.favorites().takeLast(150).forEach { fav ->
            val body = fav.split("|").drop(2).joinToString("|")
            if (body.isNotBlank()) {
                val score = tokens(body).count { it in q }
                if (score > 0) hits.add(Hit(score, "من كلامنا: " + body.take(150)))
            }
        }
        Persona.values().forEach { p ->
            val history = prefs.chatHistory(p.name)
            if (history.isNotBlank()) {
                runCatching {
                    val arr = org.json.JSONArray(history)
                    for (i in 0 until arr.length()) {
                        val text = arr.getJSONObject(i).optString("t", "")
                        if (text.length < 12) continue
                        val score = tokens(text).count { it in q }
                        if (score > 0) hits.add(Hit(score, text.take(150)))
                    }
                }
            }
        }
        return hits.sortedByDescending { it.score }
            .map { it.text }
            .distinct()
            .take(limit)
    }
}
