package com.alphaai.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Cloud inference over any OpenAI-compatible provider (Gemini, OpenRouter,
 * a custom endpoint). The base URL and model come from [Prefs]; the key is
 * read from the encrypted store and never logged.
 *
 * The caller gets a typed result, not a string, because "the cloud did not
 * answer" has to fall back to the phone model instead of being printed as if
 * it were the assistant's reply.
 */
class AiClient(private val prefs: Prefs) {

    sealed class Result {
        data class Ok(val text: String, val provider: String) : Result()
        /** 429: the free daily/minute quota is gone. */
        data class RateLimited(val retryAfterSec: Long?, val provider: String) : Result()
        /** No key saved yet - the app must show where to get one. */
        data class NoKey(val provider: String, val signupUrl: String) : Result()
        /** 401/403: the key is wrong or revoked. */
        data class BadKey(val provider: String, val detail: String) : Result()
        /** Offline, timeout, 5xx, anything else. */
        data class Failed(val detail: String, val provider: String) : Result()
    }

    data class ChatTurn(val role: String, val content: String)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun provider(): CloudProvider = CloudProviders.byId(prefs.cloudProvider)

    private fun baseUrl(): String {
        val p = provider()
        return if (p.id == CloudProviders.CUSTOM) prefs.apiBase.trimEnd('/')
        else p.baseUrl.trimEnd('/')
    }

    private fun model(): String = prefs.effectiveCloudModel()

    /**
     * One chat turn in the cloud. Never throws: every failure comes back as a
     * typed result so the caller can fall back to the on-device model.
     */
    suspend fun chatDetailed(
        history: List<ChatTurn>,
        systemPrompt: String
    ): Result = withContext(Dispatchers.IO) {
        val p = provider()
        val key = prefs.apiKey
        if (key.isBlank()) return@withContext Result.NoKey(p.label, p.signupUrl)

        try {
            val messages = JSONArray()
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
            history.takeLast(14).forEach { turn ->
                messages.put(JSONObject().put("role", turn.role).put("content", turn.content))
            }
            val bodyJson = JSONObject()
                .put("model", model())
                .put("messages", messages)
                .put("temperature", 0.7)
            val request = Request.Builder()
                .url(baseUrl() + "/chat/completions")
                .header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                when {
                    response.code == 429 -> Result.RateLimited(
                        response.header("Retry-After")?.toLongOrNull(), p.label
                    )
                    response.code == 401 || response.code == 403 ->
                        Result.BadKey(p.label, "المفتاح مرفوض (${response.code}). اعمله تاني وحطه من جديد.")
                    !response.isSuccessful -> Result.Failed(
                        "${response.code}: ${shortError(text)}", p.label
                    )
                    else -> {
                        val choices = JSONObject(text).optJSONArray("choices")
                        val content = choices?.optJSONObject(0)
                            ?.optJSONObject("message")
                            ?.optString("content")
                        if (content.isNullOrBlank()) Result.Failed("رد فاضي", p.label)
                        else Result.Ok(content.trim(), p.label)
                    }
                }
            }
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName, p.label)
        }
    }

    /** Kept for older call sites: the reply, or a readable failure line. */
    suspend fun chat(history: List<ChatTurn>, systemPrompt: String): String =
        when (val r = chatDetailed(history, systemPrompt)) {
            is Result.Ok -> r.text
            is Result.NoKey -> "مفيش مفتاح ${r.provider} متسجل. اعمل واحد مجاني من ${r.signupUrl}"
            is Result.BadKey -> r.detail
            is Result.RateLimited -> "حد الطلبات المجانية خلص دلوقتي (${r.provider})."
            is Result.Failed -> "مش قادر أوصل للسحابة (${r.detail})."
        }

    /**
     * The provider's live model list. Empty when the provider does not expose
     * one - the caller then falls back to a curated name.
     */
    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val key = prefs.apiKey
        if (key.isBlank()) return@withContext emptyList()
        runCatching {
            val request = Request.Builder()
                .url(baseUrl() + "/models")
                .header("Authorization", "Bearer $key")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext emptyList()
                val body = response.body?.string().orEmpty()
                val data = JSONObject(body).optJSONArray("data") ?: return@withContext emptyList()
                (0 until data.length()).mapNotNull {
                    data.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun shortError(body: String): String {
        val message = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()
        return (message ?: body).take(160)
    }
}
