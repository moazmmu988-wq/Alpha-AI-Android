package com.alphaai.assistant

/**
 * The cloud providers the app can talk to.
 *
 * All of them expose the OpenAI chat-completions shape, so one client covers
 * every provider and adding another is a row in this list - not new code.
 * Model names are never hardcoded as the only choice: the app asks the
 * provider for its live model list.
 */
data class CloudProvider(
    val id: String,
    val label: String,
    val baseUrl: String,
    /** Used only when the live model list cannot be read. */
    val fallbackModel: String,
    val signupUrl: String,
    /** Shown in the app, next to the local-only switch. */
    val privacyNote: String
)

object CloudProviders {

    const val GEMINI = "gemini"
    const val OPENROUTER = "openrouter"
    const val CUSTOM = "custom"

    val ALL: List<CloudProvider> = listOf(
        CloudProvider(
            GEMINI,
            "Google Gemini (مجاني)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.8-flash",
            "https://aistudio.google.com/apikey",
            "الخطة المجانية من Gemini بتستخدم كلامك لتحسين منتجات جوجل. " +
                "لو ده مش مناسبك، فعّل \"خليها على الجهاز بس\"."
        ),
        CloudProvider(
            OPENROUTER,
            "OpenRouter (موديلات مجانية)",
            "https://openrouter.ai/api/v1",
            "",
            "https://openrouter.ai/keys",
            "موديلات :free على OpenRouter بحدود 50 طلب في اليوم، " +
                "والمزوّد ممكن يستخدم الكلام للتدريب. الشغل الحساس خليه على الجهاز."
        ),
        CloudProvider(
            CUSTOM,
            "مزوّد تاني (OpenAI-compatible)",
            Prefs.DEFAULT_API_BASE,
            Prefs.DEFAULT_MODEL,
            "",
            "المزوّد ده انت اللي اخترته، فشوف شروط الخصوصية بتاعته."
        )
    )

    fun byId(id: String?): CloudProvider =
        ALL.firstOrNull { it.id == id } ?: ALL.first()

    /** A provider guessed from a base URL, so an older saved config still works. */
    fun detect(baseUrl: String): CloudProvider = when {
        baseUrl.contains("generativelanguage.googleapis.com") -> ALL[0]
        baseUrl.contains("openrouter.ai") -> ALL[1]
        else -> ALL[2]
    }
}
