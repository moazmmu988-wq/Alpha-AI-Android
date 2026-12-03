package com.alphaai.assistant

/**
 * The wake phrase, as a small closed grammar.
 *
 * Only "يا ألفا" and its close variants wake the assistant; anything else he
 * says is not transcribed into the chat, not sent anywhere and not acted on.
 * The phrase is matched at the start of the utterance, because a phrase heard
 * in the middle of a sentence is someone talking about the assistant, not to
 * it.
 */
object WakeWord {

    /** Every accepted form, longest first so "هي ألفا" wins over "ألفا". */
    private val FORMS = listOf(
        "هي ألفا", "هيا ألفا", "يا ألفا", "هي الفا", "يا الفا",
        "ألفا", "الفا", "alpha", "hey alpha"
    )

    private val REGEX = Regex(
        "^\\s*(?:هي\\s+|هيا\\s+|يا\\s+)?" +
            "(?:ألفا|الفا|alpha)(?:\\s+ai)?",
        RegexOption.IGNORE_CASE
    )

    /** True when the utterance opens with the wake phrase. */
    fun heard(text: String): Boolean = REGEX.containsMatchIn(text.trim())

    /** What he said after the wake phrase, or null when it was not there. */
    fun strip(text: String): String? {
        val trimmed = text.trim()
        val match = REGEX.find(trimmed) ?: return null
        val rest = trimmed.substring(match.range.last + 1)
            .trim()
            .trimStart('،', ',', '.', ':', '؟', '!')
            .trim()
        return rest
    }

    /**
     * Stage two of the check: when the recognizer reports confidence, a
     * similar-sounding phrase must not pass. Unknown confidence counts as a
     * pass, because most devices do not report it at all.
     */
    fun confident(scores: FloatArray?): Boolean {
        if (scores == null || scores.isEmpty()) return true
        return scores[0] >= 0.6f
    }
}
