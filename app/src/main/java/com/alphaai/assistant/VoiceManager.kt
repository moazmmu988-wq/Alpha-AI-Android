package com.alphaai.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.Locale

/**
 * One speaking pipeline for the whole app.
 *
 * - Arabic text uses the downloaded HD neural voice (Piper "Kareem" running
 *   on-device through sherpa-onnx) when it is enabled in Settings and its
 *   voice pack is on disk.
 * - Everything else uses the best installed Android TTS voice for the
 *   detected language (highest local quality first), with each character's
 *   pitch and speed.
 *
 * Listeners get onStart/onDone so the background listener can mute the mic
 * while the assistant is talking.
 */
object VoiceManager {

    interface Listener {
        fun onSpeechStart()
        fun onSpeechDone()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Default)

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var neural: OfflineTts? = null
    private var neuralFailed = false
    private var audioTrack: AudioTrack? = null
    private var speaking = false

    @Volatile
    var listener: Listener? = null

    /** Which engine produced the last audio: cloud, neural or android. */
    @Volatile
    var lastEngine: String = ""

    /** Shown next to "speaking", so a fallback is visible, not guessed. */
    fun engineLabel(): String = when (lastEngine) {
        "cloud" -> "Gemini"
        "neural" -> "HD"
        "android" -> "Android"
        else -> ""
    }

    /** Last voice problem, for the self-test screen ("no_arabic_voice"). */
    @Volatile
    var lastError: String? = null

    /** Called when the platform has no voice for the requested language. */
    @Volatile
    var onVoiceMissing: ((Boolean) -> Unit)? = null

    /** Set from Settings before speaking (manual Android-TTS voice pick). */
    @Volatile
    var manualVoiceName: String? = null

    fun init(context: Context) {
        if (tts != null) return
        // A broken or missing system TTS engine throws from the constructor on
        // some devices. A voice is a nice-to-have: the app must open without it.
        tts = runCatching {
            TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (status != TextToSpeech.SUCCESS) {
                    AppLog.add("voice", "tts init failed: $status")
                }
            }
        }.getOrNull()
        if (tts == null) AppLog.add("voice", "tts unavailable")
    }


    /** True once the platform TTS engine has finished binding. */
    fun engineReady(): Boolean = ttsReady

    /** Name of an installed offline Arabic voice, or null when there is none. */
    fun arabicVoiceName(): String? = runCatching {
        if (!ttsReady) return null
        tts?.voices
            ?.filter { it.locale.language == "ar" && !it.isNetworkConnectionRequired }
            ?.maxByOrNull { it.quality }
            ?.name
    }.getOrNull()

    /** True when Arabic text can actually be spoken on this device. */
    fun hasArabicVoice(): Boolean = arabicVoiceName() != null

    fun isSpeaking(): Boolean = speaking

    fun stop() {
        runCatching { tts?.stop() }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
        speaking = false
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
        runCatching { neural?.release() }
        neural = null
    }

    /** Speaks [text] with [persona]'s voice. Always returns via main thread. */
    fun speak(context: Context, text: String, persona: Persona, rate: Float, pitch: Float) {
        if (text.isBlank()) {
            notifyDone() // never leave a listener waiting on silence
            return
        }
        val cleaned = cleanForSpeech(text)
        if (cleaned.isBlank()) {
            notifyDone()
            return
        }
        val arabic = cleaned.any { it in '؀'..'ۿ' }
        val prefs = Prefs(context)
        // Remember the last answer so "repeat that" works later
        if (text.isNotBlank()) prefs.lastSpokenText = text
        val modelManager = ModelManager(context, prefs)
        val finalPitch = pitch * prefs.voicePitch * prefs.personaPitchFactor(persona.name)
        val tunedRate = rate * prefs.personaRateFactor(persona.name)
        manualVoiceName = prefs.selectedVoiceName.ifBlank { null }

        // Priority: cloud neural voice, then the on-device neural model, then
        // the platform engine as a stopgap so the app is never silent.
        val cloudFirst = prefs.cloudVoiceEnabled &&
            prefs.cloudProvider == CloudProviders.GEMINI &&
            prefs.apiKey.isNotBlank()

        if (cloudFirst) {
            speakCloud(context, cleaned, prefs, tunedRate)
        } else if (arabic && prefs.neuralVoiceEnabled &&
            modelManager.isDownloaded(ModelCatalog.VOICE_ID) && !neuralFailed
        ) {
            // sherpa-onnx handles long text fine in one pass.
            // The neural model is single-speaker, so persona identity comes
            // from tempo: amplify each character's rate so the four voices
            // are clearly distinct (teacher calm, cat playful, etc.).
            val neuralSpeed = (tunedRate * (1f + (persona.voiceRate - 1f) * 2.2f))
                .coerceIn(0.6f, 1.6f)
            speakNeural(context, cleaned, neuralSpeed)
        } else {
            speakChunkedAndroid(context, cleaned, arabic, tunedRate, finalPitch)
        }
    }

    /**
     * Removes formatting the voice should never read: markdown symbols,
     * emojis, URLs and leftover action tags.
     */
    fun cleanForSpeech(text: String): String {
        var out = text
        out = out.replace(Regex("\\[\\[[a-z_]+:?[^\\]]*\\]\\]"), " ") // action tags
        out = out.replace(Regex("https?://\\S+"), " ") // URLs
        out = out.replace(Regex("[*_`#>|]"), " ") // markdown
        out = out.replace(
            Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF\\u2600-\\u27BF\\uFE0F\\u2B50\\u2705\\u26A0\\u2139]+"),
            " "
        ) // emojis
        out = out.replace(Regex("\\s+"), " ").trim()
        return out
    }

    /**
     * Splits a long reply into utterances of at most ~2 sentences so very
     * long answers still play to the end on engines with length limits.
     */
    private fun splitForSpeech(text: String): List<String> {
        if (text.length <= 220) return listOf(text)
        val sentences = text.split(Regex("(?<=[.!؟?،؛])\\s+"))
            .map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.size <= 1) return listOf(text.take(400))
        val chunks = mutableListOf<String>()
        val sb = StringBuilder()
        for (s in sentences) {
            if (sb.length + s.length > 400 && sb.isNotEmpty()) {
                chunks.add(sb.toString())
                sb.clear()
            }
            sb.append(s).append(' ')
        }
        if (sb.isNotEmpty()) chunks.add(sb.toString())
        return chunks.ifEmpty { listOf(text.take(400)) }
    }

    private fun speakChunkedAndroid(context: Context, text: String, arabic: Boolean, rate: Float, pitch: Float) {
        val chunks = splitForSpeech(text)
        if (chunks.size <= 1) {
            speakAndroid(context, text, arabic, rate, pitch)
            return
        }
        init(context)
        val engine = tts
        if (engine == null || !ttsReady) {
            notifyDone()
            return
        }
        val locale = if (arabic) Locale("ar", "EG") else Locale.US
        // Google TTS ships no Arabic voice at all, and speaking into that is
        // silence - which reads as "الصوت مش شغال". Check before speaking.
        val voice = chooseBestVoice(engine, locale)
        if (voice == null) {
            val available = runCatching { engine.isLanguageAvailable(locale) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (available < TextToSpeech.LANG_AVAILABLE) {
                lastError = if (arabic) "no_arabic_voice" else "no_voice"
                runCatching { onVoiceMissing?.invoke(arabic) }
                notifyDone()
                return
            }
        }
        engine.language = locale
        voice?.let { engine.voice = it }
        engine.setPitch(pitch)
        engine.setSpeechRate(rate)
        speaking = true
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = notifyStart()
            override fun onDone(utteranceId: String?) {
                if (utteranceId?.startsWith("alpha_last") == true) {
                    speaking = false
                    notifyDone()
                }
            }

            @Deprecated("deprecated")
            override fun onError(utteranceId: String?) {
                speaking = false
                notifyDone()
            }
        })
        chunks.forEachIndexed { i, chunk ->
            val id = if (i == chunks.lastIndex) "alpha_last_${System.nanoTime()}"
            else "alpha_part_${System.nanoTime()}_$i"
            engine.speak(
                chunk,
                if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
                null, id
            )
        }
    }

    /** Short tone: lets the user hear that background listening resumed. */
    fun beep() {
        runCatching {
            val tone = android.media.ToneGenerator(
                android.media.AudioManager.STREAM_NOTIFICATION, 60
            )
            tone.startTone(android.media.ToneGenerator.TONE_PROP_ACK, 120)
            mainHandler.postDelayed({ runCatching { tone.release() } }, 300)
        }
    }

    // ---------- Cloud neural voice (Gemini TTS) ----------

    private fun speakCloud(context: Context, text: String, prefs: Prefs, speed: Float) {
        speaking = true
        lastEngine = "cloud"
        notifyStart()
        scope.launch {
            var played = false
            try {
                val voice = prefs.cloudVoiceName.ifBlank { "Kore" }
                val discovered = runCatching {
                    AiClient(prefs).discoveredModels()
                }.getOrDefault(emptyList())
                val chunks = splitForSpeech(text).ifEmpty { listOf(text) }
                for (chunk in chunks) {
                    if (!speaking) break
                    val clip = GeminiTts.synthesize(context, chunk, voice, discovered) ?: break
                    played = true
                    playPcm16AndWait(clip.pcm, clip.sampleRate, speed)
                }
            } catch (e: Throwable) {
                AppLog.add("voice", "cloud tts failed: " + (GeminiTts.lastError ?: "exception"))
            }
            if (!played) {
                // No audio came back: say it in the log and drop a tier.
                AppLog.add("voice", "cloud tts unavailable: " + (GeminiTts.lastError ?: "unknown"))
                speaking = false
                fallbackToDevice(
                    context, text, prefs,
                    text.any { it in '؀'..'ۿ' }, speed, 1.0f
                )
                return@launch
            }
            speaking = false
            notifyDone()
        }
    }

    private fun fallbackToDevice(
        context: Context,
        text: String,
        prefs: Prefs,
        arabic: Boolean,
        rate: Float,
        pitch: Float
    ) {
        val modelManager = ModelManager(context, prefs)
        if (arabic && prefs.neuralVoiceEnabled &&
            modelManager.isDownloaded(ModelCatalog.VOICE_ID) && !neuralFailed
        ) {
            speakNeural(context, text, rate.coerceIn(0.6f, 1.6f))
        } else {
            mainHandler.post { speakChunkedAndroid(context, text, arabic, rate, pitch) }
        }
    }

    /** Plays 16-bit PCM from the cloud engine and returns when it is done. */
    private suspend fun playPcm16AndWait(pcm: ByteArray, sampleRate: Int, speed: Float) {
        if (pcm.isEmpty()) return
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, pcm.size))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        audioTrack = track
        track.write(pcm, 0, pcm.size)
        val safeSpeed = speed.coerceIn(0.5f, 2f)
        if (safeSpeed != 1f) {
            runCatching {
                track.playbackParams = android.media.PlaybackParams().setSpeed(safeSpeed)
            }
        }
        track.play()
        val ms = (pcm.size / 2) * 1000L / sampleRate.coerceAtLeast(8000)
        delay((ms / safeSpeed).toLong() + 120)
        runCatching { track.stop() }
        runCatching { track.release() }
        if (audioTrack === track) audioTrack = null
    }

    // ---------- Neural HD voice (sherpa-onnx) ----------

    private fun speakNeural(context: Context, text: String, speed: Float) {
        speaking = true
        lastEngine = "neural"
        notifyStart()
        scope.launch {
            try {
                // A native model load can kill the process without an exception.
                // The breadcrumb names it, so the next launch reports the cause
                // instead of a mystery crash.
                CrashLogger.breadcrumb(context, "voice: loading neural model")
                // A native load must never block the UI, and must not hang
                // the whole reply: 20 s and it counts as failed.
                val engine = withTimeout(20_000) {
                    withContext(Dispatchers.Default) { neuralEngine(context) }
                }
                CrashLogger.clearBreadcrumb(context)
                // Sentence by sentence: speech starts on the first sentence
                // instead of waiting for the whole reply to be synthesized.
                val chunks = splitForSpeech(text).ifEmpty { listOf(text) }
                for (chunk in chunks) {
                    if (!speaking) break
                    val audio = withContext(Dispatchers.Default) {
                        engine.generate(text = chunk, sid = 0, speed = speed)
                    }
                    if (!speaking) break
                    playPcmAndWait(audio.samples, audio.sampleRate)
                }
                speaking = false
                notifyDone()
            } catch (e: Throwable) {
                neuralFailed = true
                speaking = false
                notifyDone()
                // Fall back to Android TTS so the reply is still heard
                // (TextToSpeech must be called on the main thread).
                mainHandler.post { speakAndroid(context, text, true, 1.0f, 1.0f) }
            }
        }
    }

    @Synchronized
    private fun neuralEngine(context: Context): OfflineTts {
        neural?.let { return it }
        val dir = ModelManager(context, Prefs(context)).voiceDir()
        // A native load on a missing or half-downloaded model kills the process
        // instead of throwing, so the size is checked before it is handed over.
        val model = File(dir, "ar_JO-kareem-medium.onnx")
        val tokens = File(dir, "tokens.txt")
        if (!model.isFile || model.length() < 1_000_000L || !tokens.isFile) {
            AppLog.add("voice", "neural model missing or truncated, falling back")
            throw IllegalStateException("neural model missing or truncated")
        }
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = model.absolutePath,
                    tokens = File(dir, "tokens.txt").absolutePath,
                    dataDir = File(dir, "espeak-ng-data").absolutePath
                ),
                numThreads = 2,
                provider = "cpu",
                debug = false
            )
        )
        val engine = OfflineTts(assetManager = null, config = config)
        neural = engine
        return engine
    }

    private fun playPcm(samples: FloatArray, sampleRate: Int) {
        val pcm = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, pcm.size * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        audioTrack = track
        track.setNotificationMarkerPosition(pcm.size)
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(track: AudioTrack?) {
                speaking = false
                notifyDone()
            }

            override fun onPeriodicNotification(track: AudioTrack?) {}
        })
        track.write(pcm, 0, pcm.size)
        track.play()
    }

    /** Plays one sentence and returns when it has finished playing. */
    private suspend fun playPcmAndWait(samples: FloatArray, sampleRate: Int) {
        if (samples.isEmpty()) return
        val pcm = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuffer, pcm.size * 2))
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        audioTrack = track
        track.write(pcm, 0, pcm.size)
        track.play()
        // Wait for the audio to actually leave the buffer before the next
        // sentence is synthesized, otherwise the sentences overlap.
        val playMs = pcm.size * 1000L / sampleRate.coerceAtLeast(8000)
        delay(playMs + 120)
        runCatching { track.stop() }
        runCatching { track.release() }
        if (audioTrack === track) audioTrack = null
    }

    /** Installed Android TTS voices that can speak Arabic or English. */
    fun androidVoiceNames(context: Context): List<Pair<String, String>> {
        init(context)
        val engine = tts ?: return emptyList()
        if (!ttsReady) return emptyList()
        return runCatching {
            engine.voices.orEmpty()
                .filter { it.locale.language == "ar" || it.locale.language == "en" }
                .map { it.name to (it.locale.toLanguageTag() + " · " + it.name.substringAfterLast('/')) }
                .distinctBy { it.first }
                .sortedBy { it.second }
        }.getOrDefault(emptyList())
    }

    // ---------- Android TTS (best installed voice) ----------

    private fun speakAndroid(context: Context, text: String, arabic: Boolean, rate: Float, pitch: Float) {
        lastEngine = "android"
        init(context)
        val engine = tts
        if (engine == null || !ttsReady) {
            notifyDone()
            return
        }
        val locale = if (arabic) Locale("ar", "EG") else Locale.US
        // Google TTS ships no Arabic voice at all, and speaking into that is
        // silence - which reads as "الصوت مش شغال". Check before speaking.
        val voice = chooseBestVoice(engine, locale)
        if (voice == null) {
            val available = runCatching { engine.isLanguageAvailable(locale) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (available < TextToSpeech.LANG_AVAILABLE) {
                lastError = if (arabic) "no_arabic_voice" else "no_voice"
                runCatching { onVoiceMissing?.invoke(arabic) }
                notifyDone()
                return
            }
        }
        engine.language = locale
        voice?.let { engine.voice = it }
        engine.setPitch(pitch)
        engine.setSpeechRate(rate)
        speaking = true
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = notifyStart()

            override fun onDone(utteranceId: String?) {
                speaking = false
                notifyDone()
            }

            @Deprecated("deprecated")
            override fun onError(utteranceId: String?) {
                speaking = false
                notifyDone()
            }
        })
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alpha_${System.nanoTime()}")
    }

    /** Names of the offline voices installed for [language] (for Settings). */
    fun installedVoices(language: String): List<String> {
        val engine = tts ?: return emptyList()
        if (!ttsReady) return emptyList()
        return runCatching {
            engine.voices
                ?.filter {
                    it.locale.language == language && !it.isNetworkConnectionRequired
                }
                ?.sortedByDescending { it.quality }
                ?.map { it.name }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** Picks the highest-quality installed voice for [locale], local first. */
    private fun chooseBestVoice(engine: TextToSpeech, locale: Locale): Voice? {
        val candidates = engine.voices
            ?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
            ?: return null
        // A voice the user picked in Settings always wins
        val manual = manualVoiceName
        if (!manual.isNullOrEmpty()) {
            candidates.firstOrNull { it.name == manual }?.let { return it }
        }
        return candidates.maxWithOrNull(
            compareBy<Voice> { it.quality }
                .thenBy { if (it.locale.country == locale.country) 1 else 0 }
        )
    }

    private fun notifyStart() {
        mainHandler.post { listener?.onSpeechStart() }
    }

    private fun notifyDone() {
        mainHandler.post { listener?.onSpeechDone() }
    }
}
