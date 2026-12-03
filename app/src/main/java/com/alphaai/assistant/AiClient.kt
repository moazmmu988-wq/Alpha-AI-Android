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
        data class Ok(
            val text: String,
            val provider: String,
            /** Status lines from any tool the model called on the way here. */
            val outcomes: List<String> = emptyList()
        ) : Result()
        /** 429: the free daily/minute quota is gone. */
        data class RateLimited(val retryAfterSec: Long?, val provider: String) : Result()
        /** No key saved yet - the app must show where to get one. */
        data class NoKey(val provider: String, val signupUrl: String) : Result()
        /** 401/403: the key is wrong or revoked. */
        data class BadKey(val provider: String, val detail: String) : Result()
        /** Offline, timeout, 5xx, anything else. [kind] says which failure. */
        data class Failed(
            val detail: String,
            val provider: String,
            val kind: String = KIND_OTHER
        ) : Result()
    }

    data class ChatTurn(val role: String, val content: String)

    companion object {
        const val KIND_NETWORK = "network"
        const val KIND_MODEL = "model"
        const val KIND_BADKEY = "badkey"
        const val KIND_REQUEST = "request"
        const val KIND_SERVER = "server"
        const val KIND_OTHER = "other"
    }

    /** One function call the model asked for. */
    data class ToolCall(val id: String, val name: String, val args: JSONObject)

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun provider(): CloudProvider = CloudProviders.byId(prefs.cloudProvider)

    /**
     * The message list every request sends.
     *
     * Gemini's compatibility layer drops a conversation that holds only a
     * system message, and answers INVALID_ARGUMENT "contents is not
     * specified" - so an empty history always gets one user turn.
     */
    private fun messagesFrom(systemPrompt: String, history: List<ChatTurn>): JSONArray {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        val turns = history.takeLast(14)
        turns.forEach { messages.put(JSONObject().put("role", it.role).put("content", it.content)) }
        if (turns.none { it.role == "user" }) {
            messages.put(JSONObject().put("role", "user").put("content", "مرحبا"))
        }
        return messages
    }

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
            val messages = messagesFrom(systemPrompt, history)
            val bodyJson = JSONObject()
                .put("model", model())
                .put("messages", messages)
                .put("temperature", 0.7)
            val request = Request.Builder()
                .url(baseUrl() + "/chat/completions")
                .header("Authorization", "Bearer $key")
                .apply { if (p.id == CloudProviders.GEMINI) header("x-goog-api-key", key) }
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

    /**
     * One turn with tools: the model may call phone actions, the caller runs
     * them, then the model writes the sentence the user actually hears.
     *
     * [onToolCalls] returns one short status line per call; those lines go
     * back to the model and, when the second round fails, become the reply.
     */
    suspend fun chatWithTools(
        history: List<ChatTurn>,
        systemPrompt: String,
        tools: JSONArray,
        onToolCalls: suspend (List<ToolCall>) -> List<String>
    ): Result = withContext(Dispatchers.IO) {
        val p = provider()
        val key = prefs.apiKey
        if (key.isBlank()) return@withContext Result.NoKey(p.label, p.signupUrl)

        try {
            val messages = messagesFrom(systemPrompt, history)

            val toolBody = JSONObject()
                .put("model", model())
                .put("messages", messages)
                .put("temperature", 0.7)
                .put("tools", tools)
                .put("tool_choice", "auto")
            var first = post(key, toolBody)
            // A provider whose model has no function calling answers 400. The
            // reply then comes from plain text and the [[action]] fallback.
            val firstFailure = first.result as? Result.Failed
            if (firstFailure != null &&
                (firstFailure.detail.contains("tool", true) || firstFailure.detail.startsWith("400"))
            ) {
                val plain = JSONObject()
                    .put("model", model())
                    .put("messages", messages)
                    .put("temperature", 0.7)
                first = post(key, plain)
            }
            if (first.result !is Result.Ok) return@withContext first.result
            if (first.calls.isEmpty()) return@withContext first.result

            val outcomes = runCatching {
                withContext(Dispatchers.Main) { onToolCalls(first.calls) }
            }.getOrElse { first.calls.map { "⚠️ مقدرتش أنفذ ${it.name}" } }

            // Second round: hand the results back so the model answers in
            // words. No tools this time - it has to speak.
            messages.put(
                JSONObject()
                    .put("role", "assistant")
                    .put("content", (first.result as Result.Ok).text)
                    .put("tool_calls", first.raw)
            )
            first.calls.forEachIndexed { index, call ->
                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", call.id)
                        .put("content", outcomes.getOrElse(index) { "تم" })
                )
            }
            val second = post(
                key,
                JSONObject()
                    .put("model", model())
                    .put("messages", messages)
                    .put("temperature", 0.7)
            )
            val spoken = (second.result as? Result.Ok)?.text.orEmpty()
            Result.Ok(
                spoken.ifBlank { outcomes.joinToString("\n").ifBlank { "اتنفذ ✅" } },
                p.label,
                outcomes
            )
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName, p.label)
        }
    }

    private class Raw(val result: Result, val calls: List<ToolCall>, val raw: JSONArray)

    private fun post(key: String, bodyJson: JSONObject): Raw {
        val p = provider()
        val request = Request.Builder()
            .url(baseUrl() + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .apply { if (p.id == CloudProviders.GEMINI) header("x-goog-api-key", key) }
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            when {
                response.code == 429 -> return Raw(
                    Result.RateLimited(response.header("Retry-After")?.toLongOrNull(), p.label),
                    emptyList(), JSONArray()
                )
                response.code == 401 || response.code == 403 -> return Raw(
                    Result.BadKey(p.label, "المفتاح مرفوض (${response.code}). اعمله تاني وحطه من جديد."),
                    emptyList(), JSONArray()
                )
                !response.isSuccessful -> {
                    val message = shortError(text)
                    return Raw(
                        Result.Failed("${response.code}: $message", p.label, kindOf(response.code, message)),
                        emptyList(), JSONArray()
                    )
                }
            }
            val message = runCatching {
                JSONObject(text).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            }.getOrNull()
            val content = message?.optString("content").orEmpty().trim()
            val callsJson = message?.optJSONArray("tool_calls") ?: JSONArray()
            val calls = buildList {
                for (i in 0 until callsJson.length()) {
                    val c = callsJson.optJSONObject(i) ?: continue
                    val fn = c.optJSONObject("function") ?: continue
                    val name = fn.optString("name")
                    if (name.isBlank()) continue
                    val args = runCatching {
                        JSONObject(fn.optString("arguments").ifBlank { "{}" })
                    }.getOrDefault(JSONObject())
                    add(ToolCall(c.optString("id", "call_$i"), name, args))
                }
            }
            if (content.isBlank() && calls.isEmpty()) {
                return Raw(Result.Failed("رد فاضي", p.label), emptyList(), JSONArray())
            }
            return Raw(Result.Ok(content, p.label), calls, callsJson)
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
                .apply {
                    if (provider().id == CloudProviders.GEMINI) header("x-goog-api-key", key)
                }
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

    /** The provider's own sentence, with the JSON around it removed. */
    private fun shortError(body: String): String {
        val message = runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")
        }.getOrNull()
        val clean = (message ?: body)
            .filter { it != '{' && it != '}' && it != '[' && it != ']' && it != '"' }
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        return clean.take(140)
    }

    /** Which failure this really is, so the screen can say one clear thing. */
    private fun kindOf(code: Int, message: String): String {
        val m = message.lowercase()
        return when {
            code == 401 || code == 403 || m.contains("api_key_invalid") ||
                m.contains("api key not valid") -> KIND_BADKEY
            code == 404 || m.contains("not found") || m.contains("not_found") -> KIND_MODEL
            code == 429 || m.contains("quota") || m.contains("resource_exhausted") -> KIND_OTHER
            m.contains("contents is not specified") || m.contains("invalid_argument") -> KIND_REQUEST
            code >= 500 -> KIND_SERVER
            else -> KIND_OTHER
        }
    }
}
