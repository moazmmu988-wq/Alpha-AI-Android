package com.alphaai.assistant

import android.Manifest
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
import android.os.IBinder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/** What the service heard, for whichever screen is open. */
object VoiceBus {
    @Volatile var onUtterance: ((String) -> Unit)? = null
    @Volatile var onPartial: ((String) -> Unit)? = null
    @Volatile var onLevel: ((Float) -> Unit)? = null
    @Volatile var onError: ((String) -> Unit)? = null

    /** Said while no screen was listening: delivered when the chat opens. */
    @Volatile var pendingUtterance: String? = null

    fun utterance(text: String) {
        val handler = onUtterance
        if (handler == null) pendingUtterance = text else runCatching { handler(text) }
    }

    fun partial(text: String) = runCatching { onPartial?.invoke(text) }

    fun level(value: Float) = runCatching { onLevel?.invoke(value) }

    fun error(line: String) = runCatching { onError?.invoke(line) }
}

/**
 * Continuous listening that survives the screen going off.
 *
 * Android keeps the microphone for a foreground service with the microphone
 * type, and mutes it for everything else in the background - so the recognizer
 * lives here, not in the activity. Results go out through [VoiceBus]; the chat
 * screen shows them when it is open, and the wake phrase opens it when it is
 * not.
 */
class VoiceService : Service() {

    companion object {
        const val ACTION_START = "com.alphaai.assistant.voice.START"
        const val ACTION_STOP = "com.alphaai.assistant.voice.STOP"
        const val CHANNEL_ID = "alpha_voice"
        const val NOTIFICATION_ID = 4711

        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, VoiceService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, VoiceService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            return START_NOT_STICKY
        }
        startInForeground()
        startListening()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        MicOwner.release("voice")
        releaseRecognizer()
        super.onDestroy()
    }

    // ---------- notification ----------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "الاستماع المتواصل",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "بيبان طول ما Alpha سامع في الخلفية"
            setShowBadge(false)
            enableVibration(false)
        }
        runCatching { manager.createNotificationChannel(channel) }
    }

    private fun notification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, ChatActivity::class.java)
                .putExtra("hands_free", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Alpha بيسمع")
            .setContentText("الاستماع المتواصل شغال. قول \"يا كيتي\".")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "وقف", stopIntent)
            .build()
    }

    private fun startInForeground() {
        val note = notification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                note,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
    }

    // ---------- listening ----------

    private fun startListening() {
        if (listening) return
        val prefs = Prefs(this)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            VoiceBus.error("إذن المايك مش ممنوح، فمش هقدر أسمع في الخلفية.")
            stopEverything()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            VoiceBus.error("التعرف الصوتي مش متاح على الجهاز ده.")
            stopEverything()
            return
        }
        if (!MicOwner.acquire("voice")) {
            VoiceBus.error("المايك مشغول في مكان تاني، هجرب تاني بعد شوية.")
            return
        }
        val rec = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        listening = true
        VoiceSession.listening = true
        VoiceSession.focusForListening(this, prefs.duckOthers)
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        runCatching { rec.startListening(intent) }
        VoiceSession.onSpeechActivity(prefs.voiceSilenceMs + 2500) { endUtterance() }
    }

    private fun endUtterance() {
        if (!listening) return
        VoiceSession.stopSilenceWatch()
        runCatching { recognizer?.stopListening() }
    }

    private fun restart() {
        if (!running) return
        listening = false
        VoiceSession.stopSilenceWatch()
        runCatching { recognizer?.cancel() }
        runCatching {
            android.os.Handler(mainLooper).postDelayed({ startListening() }, 350)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            VoiceSession.listening = true
        }

        override fun onBeginningOfSpeech() {
            VoiceSession.onSpeechActivity(Prefs(this@VoiceService).voiceSilenceMs) {
                endUtterance()
            }
        }

        override fun onRmsChanged(rmsdB: Float) {
            val level = VoiceSession.levelFromRms(rmsdB)
            VoiceSession.level = level
            VoiceBus.level(level)
            if (level >= VoiceSession.SPEECH_LEVEL) {
                VoiceSession.onSpeechActivity(Prefs(this@VoiceService).voiceSilenceMs) {
                    endUtterance()
                }
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) VoiceBus.partial(text)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            VoiceSession.stopSilenceWatch()
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            // Never transcribe the assistant's own voice back into the chat
            if (VoiceManager.isSpeaking()) {
                restart()
                return
            }
            if (text.isBlank()) {
                restart()
                return
            }
            if (isWakePhrase(text)) {
                VoiceSession.tick(this@VoiceService, 26)
                VoiceBus.utterance("")  // clears any partial in the open screen
                openChatForWake()
                restart()
                return
            }
            VoiceBus.utterance(text)
            restart()
        }

        override fun onError(error: Int) {
            listening = false
            VoiceSession.stopSilenceWatch()
            val silent = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (!silent) {
                VoiceBus.error(
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                        "إذن المايك اتسحب، الاستماع المتواصل وقف."
                    else "التعرف الصوتي وقع في الخلفية. جرّب تاني."
                )
            }
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                stopEverything()
                return
            }
            // Another listener (the old background mode, or a call) holds the
            // mic. Stop instead of retrying in a loop.
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_CLIENT
            ) {
                VoiceBus.error("المايك مشغول بحاجة تانية، الاستماع المتواصل وقف.")
                stopEverything()
                return
            }
            restart()
        }

        override fun onEndOfSpeech() {
            VoiceSession.stopSilenceWatch()
        }

        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun isWakePhrase(text: String): Boolean {
        val prefs = Prefs(this)
        if (!prefs.wakeWordEnabled) return false
        val said = normalize(text)
        val phrase = normalize(prefs.wakeWord.ifBlank { "يا كيتي" })
        if (phrase.isNotBlank() && said.contains(phrase)) return true
        val core = phrase.replace("يا", "").trim()
        return core.length >= 3 && said.contains(core)
    }

    private fun normalize(input: String): String = input
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ة', 'ه')
        .replace('ى', 'ي')
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun openChatForWake() {
        runCatching {
            startActivity(
                Intent(this, ChatActivity::class.java)
                    .putExtra("hands_free", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            )
        }
    }

    /** Clean stop: mic released, focus released, notification gone. */
    private fun stopEverything() {
        running = false
        listening = false
        MicOwner.release("voice")
        VoiceSession.listening = false
        VoiceSession.stopSilenceWatch()
        releaseRecognizer()
        VoiceSession.abandonFocus(this)
        if (Prefs(this).voiceBluetooth) VoiceSession.routeToBluetooth(this, false)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        runCatching { stopSelf() }
    }

    private fun releaseRecognizer() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }
}
