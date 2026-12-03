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
 * Minimal client for any OpenAI-compatible chat-completions API.
 * Settings (base URL, key, model) come from [Prefs], editable in the app.
 */
class AiClient(private val prefs: Prefs) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    data class ChatTurn(val role: String, val content: String)

    /** Returns the assistant reply, or a user-readable error message. */
    suspend fun chat(history: List<ChatTurn>, systemPrompt: String): String =
        withContext(Dispatchers.IO) {
            val key = prefs.apiKey
            if (key.isBlank()) {
                return@withContext "No AI API key is set yet. Open the More tab, paste your " +
                    "OpenAI-compatible API key there, and I can answer anything. " +
                    "لسّه مفيش مفتاح ذكاء اصطناعي متسجل - روح تبويب More وحط المفتاح."
            }

            try {
                val messages = JSONArray()
                messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
                history.takeLast(14).forEach { turn ->
                    messages.put(
                        JSONObject().put("role", turn.role).put("content", turn.content)
                    )
                }

                val bodyJson = JSONObject()
                    .put("model", prefs.apiModel)
                    .put("messages", messages)
                    .put("temperature", 0.7)

                val requestBody = bodyJson.toString()
                    .toRequestBody("application/json; charset=utf-8".toMediaType())

                val url = prefs.apiBase.trimEnd('/') + "/chat/completions"
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $key")
                    .header("Content-Type", "application/json")
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext "AI service error ${response.code}. " +
                            "Check the API key, base URL and model name in the More tab."
                    }
                    val choices = JSONObject(text).optJSONArray("choices")
                    val content = choices?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content")
                    if (content.isNullOrBlank()) {
                        "The AI service returned an empty reply. Try again."
                    } else {
                        content.trim()
                    }
                }
            } catch (e: Exception) {
                "Could not reach the AI service (${e.javaClass.simpleName}). " +
                    "Check your internet connection and API settings."
            }
        }
}
