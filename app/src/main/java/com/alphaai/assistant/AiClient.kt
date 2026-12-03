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
 * Two things this class owns, because they were the two ways the app broke on
 * a real phone:
 * - a busy provider (502/503/504) is retried, then answered by another model
 *   from the provider's own live list, never by a hardcoded name;
 * - a failure is a typed result with a [Result.Failed.kind], so no screen ever
 *   prints the provider's JSON at the user.
 */
class AiClient(private val prefs: Prefs) {

    sealed class Result {
        data class Ok(
            val text: String,
            val provider: String,
            /** Status lines from any tool the model called on the way here. */
            val outcomes: List<String> = emptyList(),
            /** Which model actually answered (may differ from the configured one). */
            val model: String = ""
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

    /** One function call the model asked for. */
    data class ToolCall(val id: String, val name: String, val args: JSONObject)

    companion object {
        const val KIND_NETWORK = "network"
        const val KIND_MODEL = "model"
        const val KIND_BADKEY = "badkey"
        const val KIND_REQUEST = "request"
        const val KIND_SERVER = "server"
        const val KIND_OTHER = "other"

        /** The one line a person sees when every model was busy. */
        const val BUSY_AR = "السيرفر مشغول دلوقتي، جرب بعد دقيقة."
    }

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

    /**
     * Which model names to try, in order: the configured one, then the
     * lightest flash/lite model the provider itself lists, then a second
     * alternative. Names come from the live list, so a retired model name
     * cannot brick the app.
     */
    suspend fun candidateModels(): List<String> {
        val first = model()
        val live = runCatching { listModels() }.getOrDefault(emptyList())
        val light = live.filter {
            val id = it.lowercase()
            (id.contains("flash") || id.contains("lite")) &&
                !id.contains("image") && !id.contains("embedding")
        }
        val lite = light.firstOrNull { it.lowercase().contains("lite") }
        return (listOf(first) + listOfNotNull(lite) + light)
            .filter { it.isNotBlank() }
            .distinct()
            .take(3)
    }

    /** The lightest model the provider lists, for setup tests and first run. */
    suspend fun lightModel(): String? {
        val live = runCatching { listModels() }.getOrDefault(emptyList())
        val light = live.filter {
            val id = it.lowercase()
            (id.contains("flash") || id.contains("lite")) &&
                !id.contains("image") && !id.contains("embedding")
        }
        return light.firstOrNull { it.lowercase().contains("lite") }
            ?: light.firstOrNull()
    }

    /**
     * One chat turn in the cloud. Never throws: every failure comes back as a
     * typed result.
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
            var last: Result = Result.Failed("", p.label, KIND_OTHER)
            for (candidate in candidateModels()) {
                val body = JSONObject()
                    .put("model", candidate)
                    .put("messages", messages)
                    .put("temperature", 0.7)
                last = post(key, body).result
                if (last is Result.Ok) {
                    return@withContext Result.Ok(last.text, last.provider, last.outcomes, candidate)
                }
                // Only a busy or unknown model is worth another model name.
                val kind = (last as? Result.Failed)?.kind
                if (kind != KIND_SERVER && kind != KIND_MODEL) return@withContext last
            }
            last
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName, p.label, KIND_NETWORK)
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

            var first: Raw = Raw(Result.Failed("", p.label, KIND_OTHER), emptyList(), JSONArray())
            var usedModel = model()
            for (candidate in candidateModels()) {
                val toolBody = JSONObject()
                    .put("model", candidate)
                    .put("messages", messages)
                    .put("temperature", 0.7)
                    .put("tools", tools)
                    .put("tool_choice", "auto")
                first = post(key, toolBody)
                usedModel = candidate
                // A provider whose model has no function calling answers 400.
                // The reply then comes from plain text and the [[action]]
                // fallback, which is still wired in the activities.
                val failure = first.result as? Result.Failed
                if (failure != null &&
                    (failure.kind == KIND_REQUEST || failure.detail.contains("tool", true))
                ) {
                    val plain = JSONObject()
                        .put("model", candidate)
                        .put("messages", messages)
                        .put("temperature", 0.7)
                    first = post(key, plain)
                }
                if (first.result is Result.Ok) break
                val kind = (first.result as? Result.Failed)?.kind
                if (kind != KIND_SERVER && kind != KIND_MODEL) return@withContext first.result
            }
            if (first.result !is Result.Ok) return@withContext first.result
            if (first.calls.isEmpty()) {
                val ok = first.result as Result.Ok
                return@withContext Result.Ok(ok.text, p.label, emptyList(), usedModel)
            }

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
                    .put("model", usedModel)
                    .put("messages", messages)
                    .put("temperature", 0.7)
            )
            val spoken = (second.result as? Result.Ok)?.text.orEmpty()
            Result.Ok(
                spoken.ifBlank { outcomes.joinToString("\n").ifBlank { "اتنفذ ✅" } },
                p.label,
                outcomes,
                usedModel
            )
        } catch (e: Exception) {
            Result.Failed(e.javaClass.simpleName, p.label, KIND_NETWORK)
        }
    }

    private class Raw(val result: Result, val calls: List<ToolCall>, val raw: JSONArray)

    /**
     * One request. A busy provider (502/503/504) gets two more tries with a
     * short backoff before anything else is decided.
     */
    private fun post(key: String, bodyJson: JSONObject): Raw {
        var attempt = 0
        while (true) {
            val raw = postOnce(key, bodyJson)
            val busy = (raw.result as? Result.Failed)?.kind == KIND_SERVER
            if (!busy || attempt >= 2) return raw
            Thread.sleep(if (attempt == 0) 1_000L else 3_000L)
            attempt++
        }
    }

    private fun postOnce(key: String, bodyJson: JSONObject): Raw {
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
                    Result.BadKey(p.label, "المفتاح مرفوض (${response.code})."),
                    emptyList(), JSONArray()
                )
                !response.isSuccessful -> {
                    val message = shortError(text)
                    val kind = kindOf(response.code, message)
                    return Raw(
                        Result.Failed("${response.code}: $message", p.label, kind),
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
                return Raw(
                    Result.Failed("رد فاضي", p.label, KIND_OTHER), emptyList(), JSONArray()
                )
            }
            return Raw(Result.Ok(content, p.label), calls, callsJson)
        }
    }

    /** Kept for older call sites: the reply, or a readable failure line. */
    suspend fun chat(history: List<ChatTurn>, systemPrompt: String): String =
        when (val r = chatDetailed(history, systemPrompt)) {
            is Result.Ok -> r.text
            is Result.NoKey -> "مفيش مفتاح ${r.provider} متسجل. اعمل واحد مجاني من ${r.signupUrl}"
            is Result.BadKey -> "المفتاح مرفوض."
            is Result.RateLimited -> "الحصة خلصت النهاردة."
            is Result.Failed -> failureLine(r)
        }

    /** One Arabic line per failure kind. Never the provider's own text. */
    fun failureLine(res: Result.Failed): String = when (res.kind) {
        KIND_BADKEY -> "المفتاح مرفوض أو ملغي. اعمله تاني وحطه من جديد."
        KIND_MODEL -> "اسم الموديل مش موجود عند المزوّد. اختار موديل من القائمة."
        KIND_REQUEST -> "الطلب اترفض (مشكلة في التطبيق). جرب تاني."
        KIND_SERVER -> BUSY_AR
        KIND_NETWORK -> "مفيش نت. اتأكد من الواي فاي أو البيانات."
        else -> "الرد ما وصلش. جرب تاني بعد شوية."
    }

    /**
     * The provider's live model list. Empty when the provider does not expose
     * one.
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
            code >= 500 -> KIND_SERVER
            code == 401 || code == 403 || m.contains("api_key_invalid") ||
                m.contains("api key not valid") -> KIND_BADKEY
            code == 404 || m.contains("not found") || m.contains("not_found") -> KIND_MODEL
            m.contains("contents is not specified") || m.contains("invalid_argument") -> KIND_REQUEST
            else -> KIND_OTHER
        }
    }
}
