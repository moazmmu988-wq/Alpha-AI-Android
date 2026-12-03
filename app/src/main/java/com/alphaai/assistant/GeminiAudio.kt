package com.alphaai.assistant

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * The microphone recording, handed to Gemini as audio.
 *
 * Nothing here transcribes anything: the WAV bytes go straight into the model
 * as an audio part, and the model both decides whether the utterance opens
 * with the wake phrase and answers it. That is what makes the wake word come
 * from the same raw stream as the request instead of from a separate text
 * pass, and it is why a quiet or noisy room can still be understood.
 */
object GeminiAudio {

    sealed class Outcome {
        /** Not addressed to the assistant: say nothing, keep listening. */
        object Skip : Outcome()

        /** A real answer, already in the user's language. */
        data class Text(val text: String) : Outcome()

        /** The audio could not be used; the caller decides what to do next. */
        data class Failed(val reason: String) : Outcome()
    }

    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"

    private const val INSTRUCTION =
        "دي تسجيل صوتي قصير من مايك الموبايل. " +
            "لو الكلام مش بيبدأ بعبارة \"يا ألفا\" أو \"ألفا\"، رد بكلمة SKIP وبس، " +
            "من غير أي كلام تاني. " +
            "لو بيبدأ بيها، افهم الطلب اللي بعد العبارة ورد عليه رد قصير " +
            "بالعامية المصرية، من غير مقدمات ومن غير شرح."

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** Models that accept audio, tried after the configured one if it refuses. */
    private val FALLBACK_MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash")

    suspend fun answer(wav: ByteArray, prefs: Prefs): Outcome = withContext(Dispatchers.IO) {
        val key = prefs.apiKey
        if (key.isBlank()) return@withContext Outcome.Failed("مفيش مفتاح")
        if (wav.size < 4_000) return@withContext Outcome.Skip

        val encoded = runCatching { Base64.encodeToString(wav, Base64.NO_WRAP) }
            .getOrElse { return@withContext Outcome.Failed("تحويل الصوت فشل") }

        val models = LinkedHashSet<String>()
        runCatching { prefs.effectiveCloudModel() }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { models.add(it) }
        models.addAll(FALLBACK_MODELS)

        var lastReason = "الصوت مش واضح"
        for (model in models) {
            val body = JSONObject()
                .put(
                    "contents",
                    org.json.JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                org.json.JSONArray()
                                    .put(JSONObject().put("text", INSTRUCTION))
                                    .put(
                                        JSONObject().put(
                                            "inline_data",
                                            JSONObject()
                                                .put("mime_type", "audio/wav")
                                                .put("data", encoded)
                                        )
                                    )
                            )
                    )
                )
                .put(
                    "generationConfig",
                    JSONObject().put("temperature", 0.4).put("maxOutputTokens", 400)
                )

            val request = Request.Builder()
                .url(ENDPOINT + model + ":generateContent")
                .header("x-goog-api-key", key)
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            val result = runCatching {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        AppLog.add("audio", "$model HTTP ${response.code}")
                        null to response.code
                    } else {
                        text to response.code
                    }
                }
            }.getOrElse { e ->
                AppLog.add("audio", "call failed: ${e.javaClass.simpleName}")
                null to -1
            }

            val bodyText = result.first
            if (bodyText == null) {
                lastReason = "مش قادر أوصل للسحابة"
                continue
            }
            val parsed = runCatching {
                JSONObject(bodyText)
                    .optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.let { parts ->
                        buildString {
                            for (i in 0 until parts.length()) {
                                val t = parts.optJSONObject(i)?.optString("text").orEmpty()
                                if (t.isNotBlank()) append(t)
                            }
                        }
                    }.orEmpty()
            }.getOrDefault("")

            if (parsed.isBlank()) {
                lastReason = "رد فاضي"
                continue
            }
            AppLog.add("audio", "$model heard ${parsed.length} chars")
            val clean = parsed.trim()
            if (clean.startsWith("SKIP", ignoreCase = true) || clean.contains("SKIP")) {
                return@withContext Outcome.Skip
            }
            return@withContext Outcome.Text(clean)
        }
        Outcome.Failed(lastReason)
    }
}
