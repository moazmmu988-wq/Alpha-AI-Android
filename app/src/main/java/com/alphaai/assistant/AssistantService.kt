package com.alphaai.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Background mode: a foreground service with a persistent notification that
 * keeps the microphone listening for commands and questions. While the
 * assistant is speaking (TTS), listening is paused and resumes afterwards.
 * Everything runs on-device: commands, then the downloaded local model.
 */
class AssistantService : Service(), VoiceManager.Listener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var prefs: Prefs
    private lateinit var commands: CommandProcessor
    private lateinit var modelManager: ModelManager

    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var waitingToResume = false

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        commands = CommandProcessor(this)
        modelManager = ModelManager(this, prefs)
        VoiceManager.init(this)
        VoiceManager.listener = this
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            prefs.backgroundListening = false
            stopSelf()
            return START_NOT_STICKY
        }
        goForeground()
        if (!active) {
            active = true
            startListening()
        }
        return START_STICKY
    }

    private fun goForeground() {
        val openIntent = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 4,
            Intent(this, AssistantService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Alpha AI is listening")
            .setContentText("Background mode is on - tap to open, or stop it here.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "Background listening", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Shows while Alpha AI listens in the background" }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    // ---------- listening loop ----------

    private fun startListening() {
        if (!active || VoiceManager.isSpeaking()) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            recognizer = it
            it.setRecognitionListener(listener)
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        runCatching { rec.startListening(intent) }
    }

    private fun stopListening() {
        runCatching { recognizer?.stopListening() }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                handleHeard(text)
            } else {
                scheduleRelisten(400)
            }
        }

        override fun onError(error: Int) {
            val delayMs = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 400L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 1500L
                SpeechRecognizer.ERROR_CLIENT -> 3000L
                else -> 1200L
            }
            scheduleRelisten(delayMs)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onEndOfSpeech() {}
    }

    private fun scheduleRelisten(delayMs: Long) {
        if (!active) return
        if (waitingToResume) return
        waitingToResume = true
        handler.postDelayed({
            waitingToResume = false
            startListening()
        }, delayMs)
    }

    // ---------- answering ----------

    private fun handleHeard(rawText: String) {
        // Optional wake word: only react when the phrase starts with it
        var text = rawText
        if (prefs.wakeWordEnabled) {
            val lower = rawText.lowercase()
            val prefixes = listOf("alpha", "ألفا", "الفا", "يا ألفا", "يا الفا")
            val matched = prefixes.firstOrNull { lower.startsWith(it) }
            if (matched == null) {
                scheduleRelisten(300)
                return
            }
            text = rawText.substring(matched.length).trim()
            if (text.isEmpty()) {
                speakAndResume("أمرني؟")
                return
            }
        }
        val result = commands.process(text)
        if (result.handled && result.needsPermission == null) {
            speakAndResume(result.reply)
            return
        }
        if (result.handled) {
            speakAndResume(result.reply)
            return
        }
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        if (model == null) {
            speakAndResume(
                "سمعتك، بس مفيش نموذج متنزل لسه. نزل نموذج من تاب الموديلات عشان أقدر أرد عليك."
            )
            return
        }
        val persona = runCatching { Persona.valueOf(prefs.backgroundPersona) }
            .getOrDefault(Persona.KITTY)
        scope.launch(Dispatchers.Default) {
            val spoken = try {
                val reply = AlphaEngine.chat(
                    this@AssistantService, modelManager, model, emptyList(), text, persona, prefs
                )
                if (reply.actions.isNotEmpty()) {
                    AlphaEngine.executeActions(this@AssistantService, reply.actions)
                }
                reply.spokenText.ifBlank { "اتنفذ ✅" }
            } catch (e: Exception) {
                "حصل خطأ في النموذج المحلي. جرب تاني."
            }
            launch(Dispatchers.Main) { speakAndResume(spoken) }
        }
    }

    private fun speakAndResume(reply: String) {
        val persona = runCatching { Persona.valueOf(prefs.backgroundPersona) }
            .getOrDefault(Persona.KITTY)
        stopListening()
        VoiceManager.speak(
            this, reply, persona,
            persona.voiceRate * prefs.voiceSpeed, persona.voicePitch
        )
    }

    // ---------- VoiceManager.Listener (pause mic while speaking) ----------

    override fun onSpeechStart() {
        stopListening()
    }

    override fun onSpeechDone() {
        scheduleRelisten(300)
    }

    override fun onDestroy() {
        active = false
        prefs.backgroundListening = false
        VoiceManager.listener = null
        VoiceManager.stop()
        runCatching { recognizer?.destroy() }
        recognizer = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.alphaai.assistant.action.STOP_LISTENING"
        private const val CHANNEL_ID = "background_listening"
        private const val NOTIF_ID = 4201

        fun start(context: Context) {
            // Starting a microphone foreground service is restricted from
            // background (e.g. after boot); never crash the caller over it.
            runCatching {
                val intent = Intent(context, AssistantService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, AssistantService::class.java).setAction(ACTION_STOP)
                )
            }
        }
    }
}
