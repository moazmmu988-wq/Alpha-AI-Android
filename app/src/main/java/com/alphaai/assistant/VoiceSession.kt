package com.alphaai.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * The listening side of voice: input level, silence timing, audio focus,
 * output routing, haptics and the utterance history.
 *
 * SpeechRecognizer reports the real input amplitude through onRmsChanged, and
 * that is what drives the mic pulse - no fake animation. The same path applies
 * the platform's echo cancellation and noise suppression to the audio it
 * listens to, so the app never opens a second microphone next to it: two
 * sessions on one mic degrade or fail outright on most phones.
 */
object VoiceSession {

    /** 0..1, refreshed from onRmsChanged while listening. */
    @Volatile
    var level: Float = 0f

    /** True between startListening and a result, error or stop. */
    @Volatile
    var listening: Boolean = false

    /** Amplitude below this is background noise, not speech. */
    const val SPEECH_LEVEL = 0.12f

    /** While the assistant speaks, only a clearly louder voice counts. */
    const val BARGE_IN_LEVEL = 0.34f

    private val handler = Handler(Looper.getMainLooper())
    private var silenceTask: Runnable? = null
    private var focusRequest: AudioFocusRequest? = null
    private var scoOn = false

    fun levelFromRms(rmsDb: Float): Float {
        // The recognizer reports roughly -2..12 dB; below 0 is near silence.
        val clamped = rmsDb.coerceIn(-2f, 12f)
        return ((clamped + 2f) / 14f).coerceIn(0f, 1f)
    }

    // ---------- silence watchdog (voice activity detection) ----------

    /**
     * Restarts the "he stopped talking" timer. Call it on every sign of speech,
     * so the timer measures silence and not the length of the sentence.
     */
    fun onSpeechActivity(timeoutMs: Int, onSilence: () -> Unit) {
        silenceTask?.let { handler.removeCallbacks(it) }
        val task = Runnable {
            silenceTask = null
            runCatching { onSilence() }
        }
        silenceTask = task
        handler.postDelayed(task, timeoutMs.coerceIn(500, 8000).toLong())
    }

    fun stopSilenceWatch() {
        silenceTask?.let { handler.removeCallbacks(it) }
        silenceTask = null
    }

    // ---------- audio focus ----------

    private fun attributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** Music and video duck while he talks, and come back when focus is freed. */
    fun focusForListening(context: Context, duck: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        abandonFocus(context)
        val req = AudioFocusRequest.Builder(
            if (duck) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        )
            .setAudioAttributes(attributes())
            .setWillPauseWhenDucked(false)
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    /** Speech takes focus for real, so a call or music is not fought over. */
    fun focusForSpeech(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        abandonFocus(context)
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes())
            .setWillPauseWhenDucked(false)
            .build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    fun abandonFocus(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    // ---------- output routing ----------

    /** Routes speech to a Bluetooth headset or speaker when one is connected. */
    fun routeToBluetooth(context: Context, on: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            @Suppress("DEPRECATION")
            if (on) {
                if (am.isBluetoothScoAvailableOffCall && !am.isBluetoothScoOn) {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    scoOn = true
                }
            } else if (scoOn) {
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
                scoOn = false
            }
        }
    }

    // ---------- haptics ----------

    fun tick(context: Context, ms: Long = 14) {
        if (!Prefs(context).voiceHaptics) return
        val v = vibrator(context) ?: return
        runCatching {
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    // ---------- language ----------

    /** Arabic letters dominate, so the utterance is Arabic; otherwise English. */
    fun looksArabic(text: String): Boolean {
        val letters = text.count { it.isLetter() }
        if (letters == 0) return false
        val arabic = text.count { it in '\u0600'..'\u06FF' }
        return arabic * 2 >= letters
    }

    /** The locale to recognize the next utterance in. */
    fun languageFor(text: String, fallback: String): String =
        if (looksArabic(text)) fallback else "en-US"

    // ---------- utterance history ----------

    fun record(context: Context, transcript: String, reply: String) {
        if (transcript.isBlank() && reply.isBlank()) return
        val prefs = Prefs(context)
        val old = runCatching { JSONArray(prefs.voiceHistoryJson.ifBlank { "[]" }) }
            .getOrDefault(JSONArray())
        val out = JSONArray()
        out.put(
            JSONObject()
                .put("t", transcript)
                .put("r", reply)
                .put("at", System.currentTimeMillis())
        )
        for (i in 0 until minOf(old.length(), 99)) {
            runCatching { out.put(old.getJSONObject(i)) }
        }
        prefs.voiceHistoryJson = out.toString()
    }

    /** Newest first: transcript, reply, timestamp. */
    fun history(context: Context): List<Triple<String, String, Long>> {
        val arr = runCatching {
            JSONArray(Prefs(context).voiceHistoryJson.ifBlank { "[]" })
        }.getOrDefault(JSONArray())
        val out = mutableListOf<Triple<String, String, Long>>()
        for (i in 0 until arr.length()) {
            val row = runCatching { arr.getJSONObject(i) }.getOrNull() ?: continue
            out.add(
                Triple(
                    row.optString("t"),
                    row.optString("r"),
                    row.optLong("at")
                )
            )
        }
        return out
    }

    fun clearHistory(context: Context) {
        Prefs(context).voiceHistoryJson = "[]"
    }
}
