package com.alphaai.assistant

import android.content.Context
import android.util.Base64
import android.util.LruCache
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
 * The cloud neural voice: Gemini TTS on the key he already has, so no extra
 * signup. The model returns raw audio; this class turns it into PCM the
 * player can take, caches repeated sentences, and reports failure instead of
 * throwing, so the caller can drop to the on-device engine.
 */
object GeminiTts {

    private const val HOST = "https://generativelanguage.googleapis.com/v1beta"

    /** 30 prebuilt studio voices, the same set the Gemini docs list. */
    val VOICES: List<Pair<String, String>> = listOf(
        "Kore" to "Kore — حازم",
        "Puck" to "Puck — مرح",
        "Zephyr" to "Zephyr — مشرق",
        "Charon" to "Charon — معلوماتي",
        "Fenrir" to "Fenrir — متحمس",
        "Leda" to "Leda — شبابي",
        "Orus" to "Orus — حازم",
        "Aoede" to "Aoede — خفيف",
        "Callirrhoe" to "Callirrhoe — هادي",
        "Autonoe" to "Autonoe — مشرق",
        "Enceladus" to "Enceladus — نفسي",
        "Iapetus" to "Iapetus — واضح",
        "Umbriel" to "Umbriel — هادي",
        "Algieba" to "Algieba — ناعم",
        "Despina" to "Despina — ناعم",
        "Erinome" to "Erinome — واضح",
        "Algenib" to "Algenib — خشن",
        "Rasalgethi" to "Rasalgethi — معلوماتي",
        "Laomedeia" to "Laomedeia — مرح",
        "Achernar" to "Achernar — ناعم",
        "Alnilam" to "Alnilam — حازم",
        "Schedar" to "Schedar — متساوي",
        "Gacrux" to "Gacrux — ناضج",
        "Pulcherrima" to "Pulcherrima — جسور",
        "Achird" to "Achird — ودود",
        "Zubenelgenubi" to "Zubenelgenubi — عادي",
        "Vindemiatrix" to "Vindemiatrix — لطيف",
        "Sadachbia" to "Sadachbia — حيوي",
        "Sadaltager" to "Sadaltager — واسع المعرفة",
        "Sulafat" to "Sulafat — دافي"
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 24 clips is plenty for repeated phrases inside one conversation. */
    private val cache = object : LruCache<String, ByteArray>(24) {}

    data class Clip(val pcm: ByteArray, val sampleRate: Int)

    @Volatile
    var lastError: String? = null

    @Volatile
    var lastModel: String? = null

    /** Models worth trying, best first. The key's own list is trusted first. */
    private fun candidates(discovered: List<String>): List<String> {
        val fromKey = discovered.filter { it.contains("tts") }
        val known = listOf(
            "gemini-3.8-flash-tts",
            "gemini-3.1-flash-tts-preview",
            "gemini-2.5-flash-preview-tts",
            "gemini-2.5-pro-preview-tts"
        )
        return (fromKey + known).distinct()
    }

    suspend fun synthesize(
        context: Context,
        text: String,
        voice: String,
        discovered: List<String> = emptyList()
    ): Clip? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext null
        val key = runCatching { Prefs(context).apiKey }.getOrDefault("")
        if (key.isBlank()) {
            lastError = "no_key"
            return@withContext null
        }
        val cacheKey = voice + "|" + clean
        cache.get(cacheKey)?.let { return@withContext Clip(it, 24000) }

        for (model in candidates(discovered)) {
            val clip = runCatching { requestGenerate(model, key, clean, voice) }.getOrNull()
            if (clip != null && clip.pcm.isNotEmpty()) {
                lastModel = model
                lastError = null
                cache.put(cacheKey, clip.pcm)
                return@withContext clip
            }
        }
        // Newer keys answer on the interactions endpoint instead
        for (model in candidates(discovered).take(2)) {
            val clip = runCatching { requestInteractions(model, key, clean, voice) }.getOrNull()
            if (clip != null && clip.pcm.isNotEmpty()) {
                lastModel = model
                lastError = null
                cache.put(cacheKey, clip.pcm)
                return@withContext clip
            }
        }
        if (lastError == null) lastError = "no_audio"
        return@withContext null
    }

    /** The documented TTS call: text in, audio out. */
    private fun requestGenerate(model: String, key: String, text: String, voice: String): Clip? {
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", text))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voice)
                            )
                        )
                    )
            )
        val request = Request.Builder()
            .url("$HOST/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                lastError = "http_" + response.code
                return null
            }
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val part = json.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
            val inline = part?.optJSONObject("inlineData") ?: part?.optJSONObject("inline_data")
            val data = inline?.optString("data").orEmpty()
            if (data.isBlank()) {
                lastError = "empty_audio"
                return null
            }
            val mime = inline?.optString("mimeType") ?: inline?.optString("mime_type").orEmpty()
            return decode(data, mime)
        }
    }

    /** Newer TTS models answer here; the audio sits in the step content. */
    private fun requestInteractions(model: String, key: String, text: String, voice: String): Clip? {
        val body = JSONObject()
            .put("model", model)
            .put(
                "input",
                JSONArray().put(
                    JSONObject()
                        .put("type", "user_input")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject().put("type", "text").put("text", text)
                            )
                        )
                )
            )
            .put(
                "response_format",
                JSONObject()
                    .put("type", "audio")
                    .put("mime_type", "audio/l16")
                    .put("sample_rate", 24000)
            )
            .put(
                "generation_config",
                JSONObject().put(
                    "speech_config",
                    JSONArray().put(JSONObject().put("voice", voice))
                )
            )
        val request = Request.Builder()
            .url("$HOST/interactions")
            .header("x-goog-api-key", key)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) return null
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val data = findAudioData(json) ?: return null
            return decode(data, "audio/l16;rate=24000")
        }
    }

    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** Base64 to PCM, stripping a WAV header when the model sends one. */
    private fun decode(data: String, mime: String): Clip? {
        val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: return null
        val rate = Regex("rate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 24000
        if (bytes.size > 44 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte()) {
            var offset = 12
            while (offset + 8 <= bytes.size) {
                val id = String(bytes, offset, 4, Charsets.US_ASCII)
                val size = (bytes[offset + 4].toInt() and 0xFF) or
                    ((bytes[offset + 5].toInt() and 0xFF) shl 8) or
                    ((bytes[offset + 6].toInt() and 0xFF) shl 16) or
                    ((bytes[offset + 7].toInt() and 0xFF) shl 24)
                if (id == "data") {
                    val start = offset + 8
                    val end = minOf(start + size, bytes.size)
                    return Clip(bytes.copyOfRange(start, end), rate)
                }
                offset += 8 + size
            }
        }
        return Clip(bytes, rate)
    }

    private fun findAudioData(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val name = keys.next()
                    val value = node.opt(name)
                    if (value is String && value.length > 500 && name == "data") return value
                    findAudioData(value)?.let { return it }
                }
            }

            is JSONArray -> {
                for (i in 0 until node.length()) {
                    findAudioData(node.opt(i))?.let { return it }
                }
            }
        }
        return null
    }
}
