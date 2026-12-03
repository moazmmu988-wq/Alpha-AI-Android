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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

    fun init(context: Context) {
        if (tts == null) {
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
            }
        }
    }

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
        if (text.isBlank()) return
        val arabic = text.any { it in '؀'..'ۿ' }
        val prefs = Prefs(context)
        val modelManager = ModelManager(context, prefs)

        if (arabic && prefs.neuralVoiceEnabled &&
            modelManager.isDownloaded(ModelCatalog.VOICE_ID) && !neuralFailed
        ) {
            speakNeural(context, text, rate)
        } else {
            speakAndroid(context, text, arabic, rate, pitch)
        }
    }

    // ---------- Neural HD voice (sherpa-onnx) ----------

    private fun speakNeural(context: Context, text: String, speed: Float) {
        speaking = true
        notifyStart()
        scope.launch {
            try {
                val engine = neuralEngine(context)
                val audio = withContext(Dispatchers.Default) {
                    engine.generate(text = text, sid = 0, speed = speed)
                }
                playPcm(audio.samples, audio.sampleRate)
            } catch (e: Throwable) {
                neuralFailed = true
                speaking = false
                notifyDone()
                // Fall back to Android TTS so the reply is still heard
                speakAndroid(context, text, true, 1.0f, 1.0f)
            }
        }
    }

    @Synchronized
    private fun neuralEngine(context: Context): OfflineTts {
        neural?.let { return it }
        val dir = ModelManager(context, Prefs(context)).voiceDir()
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = File(dir, "ar_JO-kareem-medium.onnx").absolutePath,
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

    // ---------- Android TTS (best installed voice) ----------

    private fun speakAndroid(context: Context, text: String, arabic: Boolean, rate: Float, pitch: Float) {
        init(context)
        val engine = tts
        if (engine == null || !ttsReady) {
            notifyDone()
            return
        }
        val locale = if (arabic) Locale("ar", "EG") else Locale.US
        engine.language = locale
        chooseBestVoice(engine, locale)?.let { engine.voice = it }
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

    /** Picks the highest-quality installed voice for [locale], local first. */
    private fun chooseBestVoice(engine: TextToSpeech, locale: Locale): Voice? {
        val candidates = engine.voices
            ?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
            ?: return null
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
