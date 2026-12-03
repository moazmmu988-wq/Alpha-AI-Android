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
        /** The model answered with no text at all. */
        const val KIND_EMPTY = "empty"
        /** Safety / recitation filter stopped the answer. */
        const val KIND_BLOCKED = "blocked"
        /** The answer was cut before any text came out. */
        const val KIND_TRUNCATED = "truncated"

        /** Upper bound on one turn, so a long chat cannot blow the request. */
        private const val MAX_TURN_CHARS = 6_000

        /** Upper bound on the whole conversation sent in one request. */
        private const val MAX_BODY_CHARS = 24_000

        /** The one line a person sees when every model was busy. */
        const val BUSY_AR = "السيرفر مشغول دلوقتي، جرب بعد دقيقة."
    }

    /** Hard ceiling on screen steps for one instruction. */
    private val MAX_STEPS = 8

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
        val sys = systemPrompt.trim()
        if (sys.isNotEmpty()) {
            messages.put(JSONObject().put("role", "system").put("content", sys))
        }

        // Normalise the conversation before it leaves the phone.
        //
        // The provider rejects a body it cannot map, and its 400 does not say
        // which turn is wrong. The screen can produce two assistant bubbles in
        // a row (one per tool result), an empty text, or a history that starts
        // with an answer - each of those used to poison every later request,
        // because history is saved and rebuilt on each send. So: drop empty
        // text, merge consecutive turns with the same role, make it open and
        // end with the user, and cap the size of each turn.
        val merged = ArrayList<Pair<String, String>>()
        history.takeLast(20).forEach { turn ->
            val text = turn.content.trim()
            if (text.isEmpty()) return@forEach
            val role = if (turn.role.equals("user", true)) "user" else "assistant"
            val last = merged.lastOrNull()
            if (last != null && last.first == role) {
                merged[merged.size - 1] = role to (last.second + "\n" + text)
            } else {
                merged.add(role to text)
            }
        }
        while (merged.isNotEmpty() && merged.first().first == "assistant") merged.removeAt(0)
        while (merged.isNotEmpty() && merged.last().first == "assistant") {
            merged.removeAt(merged.size - 1)
        }
        if (merged.isEmpty()) merged.add("user" to "مرحبا")
        // A very long chat is a rejected request too: keep the newest turns
        // until the body is a size every model accepts.
        while (merged.size > 1 && merged.sumOf { it.second.length } > MAX_BODY_CHARS) {
            merged.removeAt(0)
        }

        merged.takeLast(14).forEach { (role, text) ->
            messages.put(
                JSONObject().put("role", role).put("content", text.take(MAX_TURN_CHARS))
            )
        }
        return messages
    }

    /**
     * The ids this key can actually use, lightest first.
     *
     * Fetched from the provider's own /models, cached for half a day so a chat
     * message does not pay for a second request. A name that is not in this
     * list is never sent: that is how "gemini-3.8-flash" answered 503 for days.
     */
    suspend fun discoveredModels(force: Boolean = false): List<String> {
        val cached = prefs.cloudModelsCache.split(',').filter { it.isNotBlank() }
        val fresh = System.currentTimeMillis() - prefs.cloudModelsAt < 12 * 60 * 60 * 1000L
        if (!force && cached.isNotEmpty() && fresh) return orderByWeight(cached)
        val live = runCatching { listModels() }.getOrDefault(emptyList())
            .filter { it.isNotBlank() && !it.contains("embedding") && !it.contains("image") }
        if (live.isNotEmpty()) prefs.cloudModelsCache = live.joinToString(",")
        return orderByWeight(if (live.isNotEmpty()) live else cached)
    }

    /** lite first, then flash, then everything else - light models answer more. */
    private fun orderByWeight(ids: List<String>): List<String> = ids.sortedBy { id ->
        val n = id.lowercase()
        when {
            n.contains("lite") -> 0
            n.contains("flash") -> 1
            n.contains("pro") -> 3
            else -> 2
        }
    }

    /**
     * Which model names to try, in order: the configured one when the provider
     * still lists it, then the lightest ones. Names come from the live list.
     */
    suspend fun candidateModels(wanted: Int = 3): List<String> {
        val known = discoveredModels()
        val first = model()
        val usable = if (known.isEmpty()) listOf(first) else known
        if (known.isNotEmpty() && known.none { it == first }) {
            // The configured name is gone: keep it only if nothing is known.
            prefs.cloudModel = known.first()
        }
        val ordered = if (known.any { it == first }) listOf(first) + usable else usable
        return ordered.filter { it.isNotBlank() }.distinct().take(wanted)
    }

    /** The lightest model the provider lists, for setup tests and first run. */
    suspend fun lightModel(): String? = discoveredModels().firstOrNull()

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
            for (candidate in candidateModels(wanted = 5)) {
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
            // A plain network failure is not a crash: never leave a breadcrumb
            // that would be read as "the app died here" on the next launch.
            CrashLogger.clearBreadcrumb()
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
            for (candidate in candidateModels(wanted = 5)) {
                val toolBody = JSONObject()
                    .put("model", candidate)
                    .put("messages", messages)
                    .put("temperature", 0.7)
                    .put("tools", tools)
                    .put("tool_choice", "auto")
                AppLog.add(
                    "api",
                    "tools=${tools.length()} body=${toolBody.toString().length}b model=$candidate"
                )
                first = post(key, toolBody)
                usedModel = candidate
                // A provider whose model has no function calling answers 400.
                // The reply then comes from plain text and the [[action]]
                // fallback, which is still wired in the activities.
                val failure = first.result as? Result.Failed
                if (failure != null &&
                    (failure.kind == KIND_REQUEST || failure.detail.contains("tool", true))
                ) {
                    // The provider refused the body. Retry once without tools so
                    // a plain answer is still possible, but say it in the log:
                    // this path is why the assistant once claimed it had no tools.
                    // Keep the tools. A rejected body is usually tool_choice or
                    // one schema keyword, not the tools themselves, and a retry
                    // without tools is why the assistant once answered "I have
                    // no tools" to a phone request.
                    AppLog.add(
                        "api",
                        "tools rejected (${failure.detail.take(120)}), retrying without tool_choice"
                    )
                    val noChoice = JSONObject()
                        .put("model", candidate)
                        .put("messages", messages)
                        .put("temperature", 0.7)
                        .put("tools", tools)
                    first = post(key, noChoice)
                    if ((first.result as? Result.Failed)?.kind == KIND_REQUEST) {
                        // Last resort: no tools at all. The prompt tells the
                        // model to fall back to a [[action]] line, which the
                        // app still executes, so phone control survives.
                        AppLog.add("api", "tools still rejected, plain fallback")
                        val plain = JSONObject()
                            .put("model", candidate)
                            .put("messages", messages)
                            .put("temperature", 0.7)
                        first = post(key, plain)
                    }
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

            // ---- the agent loop ----
            // One instruction can need several screens: open the app, find the
            // search box, type, tap the result, go back. The model keeps taking
            // steps until it stops asking for actions, and a hard cap stops a
            // model that would otherwise wander forever.
            var step = 0
            var calls = first.calls
            var raw = first.raw
            var saidText = (first.result as Result.Ok).text.trim()
            val allOutcomes = ArrayList<String>()
            var capped = false
            while (calls.isNotEmpty()) {
                val outcomes = runCatching {
                    withContext(Dispatchers.Main) { onToolCalls(calls) }
                }.getOrElse { calls.map { "⚠️ مقدرتش أنفذ ${it.name}" } }
                allOutcomes.addAll(outcomes)
                val callsJson = if (raw.length() > 0) raw else JSONArray().apply {
                    calls.forEach { c ->
                        put(
                            JSONObject().put("id", c.id).put("type", "function")
                                .put(
                                    "function",
                                    JSONObject().put("name", c.name)
                                        .put("arguments", c.args.toString())
                                )
                        )
                    }
                }
                messages.put(
                    JSONObject()
                        .put("role", "assistant")
                        .put("content", saidText)
                        .put("tool_calls", callsJson)
                )
                calls.forEachIndexed { index, call ->
                    messages.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", call.id)
                            .put("content", outcomes.getOrElse(index) { "تم" })
                    )
                }
                step++
                if (step >= MAX_STEPS) {
                    capped = true
                    AppLog.add("agent", "step cap reached at $step")
                    break
                }
                val next = post(
                    key,
                    JSONObject()
                        .put("model", usedModel)
                        .put("messages", messages)
                        .put("temperature", 0.7)
                        .put("tools", tools)
                        .put("tool_choice", "auto")
                )
                val nextOk = next.result as? Result.Ok ?: break
                saidText = nextOk.text.trim()
                calls = next.calls
                raw = next.raw
            }
            if (capped) {
                allOutcomes.add("⏹️ وقفت بعد $MAX_STEPS خطوة عشان مكملش لف. قولي تحب أكمل إزاي.")
            }
            Result.Ok(
                saidText.ifBlank { allOutcomes.joinToString("\n").ifBlank { "اتنفذ ✅" } },
                p.label,
                allOutcomes,
                usedModel
            )
        } catch (e: Exception) {
            // A plain network failure is not a crash: never leave a breadcrumb
            // that would be read as "the app died here" on the next launch.
            CrashLogger.clearBreadcrumb()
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
        val askedModel = bodyJson.optString("model")
        val request = Request.Builder()
            .url(baseUrl() + "/chat/completions")
            .header("Authorization", "Bearer $key")
            .apply { if (p.id == CloudProviders.GEMINI) header("x-goog-api-key", key) }
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        // If the process dies inside this call (native socket or TLS crash),
        // the next launch names it instead of guessing.
        CrashLogger.breadcrumb("request: ${p.id}/$askedModel")
        client.newCall(request).execute().use { response ->
            CrashLogger.clearBreadcrumb()
            val text = response.body?.string().orEmpty()
            AppLog.add("api", "${p.id}/$askedModel -> ${response.code} ${rolesOf(bodyJson)}")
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
                    // The provider names the exact field and index in this
                    // body ("contents[3].parts[0]"). It is the only way to fix
                    // a 400 instead of guessing, so it goes to the app log,
                    // which the shared crash file carries.
                    AppLog.add("api", "HTTP ${response.code} body: ${text.take(900)}")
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
            val finish = message?.optString("finish_reason").orEmpty()
            if (content.isBlank() && calls.isEmpty()) {
                val kind = when {
                    finish.equals("SAFETY", true) || finish.equals("RECITATION", true) ||
                        finish.equals("BLOCKLIST", true) -> KIND_BLOCKED
                    finish.equals("MAX_TOKENS", true) -> KIND_TRUNCATED
                    finish.isBlank() -> KIND_EMPTY
                    else -> KIND_EMPTY
                }
                AppLog.add("api", "empty reply finish=$finish")
                return Raw(Result.Failed("رد فاضي ($finish)", p.label, kind), emptyList(), JSONArray())
            }
            return Raw(Result.Ok(content, p.label), calls, callsJson)
        }
    }

    /** The role sequence sent, so a rejected body can be read from the log. */
    private fun rolesOf(body: JSONObject): String = runCatching {
        val arr = body.optJSONArray("messages") ?: return "no messages"
        (0 until arr.length()).joinToString(",") { i ->
            when (arr.optJSONObject(i)?.optString("role")) {
                "user" -> "u"
                "assistant" -> "a"
                "system" -> "s"
                "tool" -> "t"
                else -> "?"
            }
        }
    }.getOrDefault("?")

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
        KIND_REQUEST -> "الموديل مش فاهم الطلب ده. جرب تكتبه بطريقة تانية."
        KIND_EMPTY -> "الموديل مردش بأي كلام. جرب تبعت الرسالة تاني."
        KIND_BLOCKED -> "الموديل رفض يرد على الرسالة دي. جرب تصيغها بطريقة تانية."
        KIND_TRUNCATED -> "الرد اتقطع قبل ما يبدأ. جرب رسالة أقصر."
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
