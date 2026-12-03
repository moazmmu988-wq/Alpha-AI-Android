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
import kotlinx.coroutines.withContext

/**
 * Background mode: a foreground service with a persistent notification that
 * keeps the microphone listening for commands and questions. While the
 * assistant is speaking (TTS), listening is paused and resumes afterwards.
 * Commands run on-device; replies come from the cloud (AiClient).
 */
class AssistantService : Service(), VoiceManager.Listener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var prefs: Prefs
    private lateinit var commands: CommandProcessor

    private var recognizer: SpeechRecognizer? = null
    private var active = false
    private var waitingToResume = false

    /** True from hearing a request until the spoken answer fully finishes:
     *  the mic stays completely closed while the model thinks AND speaks. */
    @Volatile
    private var busy = false
    private var stopAfterSpeech = false

    /** Destructive actions waiting for a spoken yes/no from the user. */
    private var pendingRisky: List<AlphaEngine.Action>? = null

    /** Failsafe: never leave the mic closed forever if a callback is lost. */
    private val busyWatchdog = Runnable {
        if (busy) {
            busy = false
            if (active) scheduleRelisten(500)
        }
    }

    /** Watchdog must outlive the longest possible generation, or the mic
     *  reopens while the model is still thinking and double-handles speech. */
    private fun watchdogMs(): Long = (prefs.genTimeoutSec + 60) * 1000L

    private fun setBusy() {
        busy = true
        handler.removeCallbacks(busyWatchdog)
        handler.postDelayed(busyWatchdog, watchdogMs())
    }

    private fun clearBusy() {
        busy = false
        handler.removeCallbacks(busyWatchdog)
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        commands = CommandProcessor(this)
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
        // Run only when there is a working brain: the cloud key.
        val hasBrain = prefs.apiKey.isNotBlank()
        if (!hasBrain) {
            prefs.backgroundListening = false
            goForeground() // required after startForegroundService, then exit
            notifyNeedsModel()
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
        val chatIntent = PendingIntent.getActivity(
            this, 6,
            Intent(this, ChatActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Alpha AI is listening")
            .setContentText("Background mode is on - tap to open, or stop it here.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .addAction(0, "Open chat", chatIntent)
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
        if (!active || busy || VoiceManager.isSpeaking()) return
        // Raw mode: the microphone itself goes to the model. No transcript is
        // made on the device, so nothing is lost before the model hears it.
        if (prefs.rawAudioMode) {
            startRawListening()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        // Politeness: never open the mic over music or a video - the
        // recognizer would transcribe the song and nobody can talk anyway.
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            if (am.isMusicActive) {
                scheduleRelisten(30_000)
                return
            }
        }
        if (!MicOwner.acquire("service")) return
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
            // Local recognition first, so the background loop does not depend
            // on the network for hearing its own wake word.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        runCatching { rec.startListening(intent) }
    }

    private fun stopListening() {
        runCatching { recognizer?.stopListening() }
        // The raw session is NOT closed here: it lives as long as the service.
        VoiceSession.listening = false
        MicOwner.release("service")
        MicOwner.release("raw")
    }

    /** One PCM stream to the model, with the pre-roll and filters in RawAudio. */
    private fun startRawListening() {
        if (RawAudio.isRunning()) return
        if (!MicOwner.acquire("raw")) return
        VoiceSession.listening = true
        RawAudio.start(
            this,
            onUtterance = { wav -> handler.post { handleRawUtterance(wav) } },
            onError = { message ->
                AppLog.add("raw", message)
                MicOwner.release("raw")
                // A mic that cannot open must not leave the service mute.
                prefs.rawAudioMode = false
                if (active) scheduleRelisten(600)
            }
        )
    }

    /**
     * A finished utterance, as audio. The model decides whether it opens with
     * the wake phrase and answers it in one call.
     */
    /**
     * Answers in the last twenty seconds.
     *
     * A loop here is what the user hears as a word repeating forever: the
     * assistant answers, the microphone hears its own voice, and that becomes
     * the next question. The echo guard stops the audio side; this stops the
     * answer side by refusing to speak four times in twenty seconds without
     * being asked.
     */
    private val recentAnswers = ArrayDeque<Long>()

    private fun loopGuardTripped(): Boolean {
        val now = System.currentTimeMillis()
        recentAnswers.addLast(now)
        while (recentAnswers.isNotEmpty() && now - recentAnswers.first() > 20_000L) {
            recentAnswers.removeFirst()
        }
        return recentAnswers.size >= 4
    }

    private fun handleRawUtterance(wav: ByteArray) {
        if (!active || busy) return
        if (loopGuardTripped()) {
            AppLog.add("raw", "loop guard: too many answers, pausing")
            RawAudio.mute(true)
            handler.postDelayed({ RawAudio.mute(false) }, 8_000)
            return
        }
        setBusy()
        CrashLogger.breadcrumb(this, "raw: utterance sent")
        scope.launch {
            val outcome = runCatching { GeminiAudio.answer(wav, prefs) }.getOrElse { e ->
                AppLog.add("raw", "answer crashed: ${e.javaClass.simpleName}")
                GeminiAudio.Outcome.Failed("خطأ داخلي")
            }
            CrashLogger.clearBreadcrumb(this@AssistantService)
            when (outcome) {
                is GeminiAudio.Outcome.Text -> {
                    AppLog.add("raw", "answered ${outcome.text.length} chars")
                    val command = withContext(Dispatchers.IO) {
                        runCatching { commands.process(outcome.text) }.getOrNull()
                    }
                    val spoken = when {
                        command == null -> outcome.text
                        command.handled -> command.reply.ifBlank { outcome.text }
                        else -> outcome.text
                    }
                    speakAndResume(spoken)
                }
                is GeminiAudio.Outcome.Skip -> {
                    // Not addressed to the assistant: say nothing at all.
                    clearBusy()
                }
                is GeminiAudio.Outcome.Failed -> {
                    AppLog.add("raw", "audio unusable: ${outcome.reason}")
                    // The model would not take the audio: fall back to the
                    // recognizer for this session rather than go silent.
                    prefs.rawAudioMode = false
                    clearBusy()
                    scheduleRelisten(400)
                }
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                silentTurns = 0
                lastSpeechAt = System.currentTimeMillis()
                handleHeard(text)
            } else {
                scheduleRelisten(silentDelay(400))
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
            val wait = if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) silentDelay(delayMs) else delayMs
            if (wait > 0) scheduleRelisten(wait)
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onEndOfSpeech() {}
    }

    /** Silent turns in a row, and when speech was last actually heard. */
    private var silentTurns = 0
    private var lastSpeechAt = System.currentTimeMillis()

    /**
     * A loop that hears nothing must not spin at full rate forever.
     *
     * Each silent turn doubles the wait (capped at eight seconds), and a long
     * idle stretch ends continuous mode with one short line instead of
     * burning the battery in a loop that will never hear anything.
     */
    private fun silentDelay(base: Long): Long {
        silentTurns++
        val idleMs = System.currentTimeMillis() - lastSpeechAt
        // Raw mode never times out: the mic stays open until the app or the
        // user closes it. Only the recognizer loop backs off and leaves.
        if (prefs.rawAudioMode) return minOf(base * (1L shl minOf(silentTurns, 4)), 8_000L)
        if (silentTurns > 14 || idleMs > 120_000L) {
            AppLog.add("listen", "idle out after $silentTurns silent turns")
            stopContinuousQuietly()
            return 0L
        }
        val factor = 1L shl minOf(silentTurns, 4)
        return minOf(base * factor, 8_000L)
    }

    /** One short line, then continuous mode ends on its own. */
    private fun stopContinuousQuietly() {
        if (!active) return
        runCatching { Prefs(this).backgroundListening = false }
        stopAfterSpeech = true
        runCatching {
            val persona = Persona.valueOf(Prefs(this).backgroundPersona)
            VoiceManager.speak(
                this,
                "قفلت الاستماع عشان مفيش كلام. قولي يا ألفا لما تحتاجني.",
                persona,
                persona.voiceRate * Prefs(this).voiceSpeed,
                persona.voicePitch
            )
        }
        if (!VoiceManager.isSpeaking()) stopSelf()
    }

    private fun scheduleRelisten(delayMs: Long) {
        if (!active || busy) return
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
            // Only an utterance that opens with the wake phrase is acted on.
            // Everything else is ignored: not transcribed, not sent anywhere.
            val rest = WakeWord.strip(rawText)
            if (rest == null) {
                scheduleRelisten(300)
                return
            }
            text = rest
            if (text.isEmpty()) {
                setBusy()
                speakAndResume("أمرني؟")
                return
            }
        }
        // Mic stays closed from here until the spoken answer finishes.
        setBusy()
        stopListening()

        // A destructive action is waiting for spoken confirmation
        pendingRisky?.let { risky ->
            val lower = text.lowercase()
            val yes = listOf("أيوه", "ايوه", "آيوه", "نعم", "اوكي", "تمام", "yes", "ok", "نفذ")
                .any { lower.contains(it) }
            val no = listOf("لأ", "لا", "كانسل", "إلغاء", "الغي", "no", "cancel")
                .any { lower.contains(it) }
            when {
                yes -> {
                    pendingRisky = null
                    val results = AlphaEngine.executeActions(this, risky)
                    speakAndResume(results.joinToString(" ").ifBlank { "اتنفذ ✅" })
                    return
                }
                no -> {
                    pendingRisky = null
                    speakAndResume("تمام، ملغي ✋")
                    return
                }
                else -> {
                    speakAndResume("مفهمتش - أنفذ ولا ألغي؟ قول أيوه أو لأ.")
                    return
                }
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
        if (prefs.apiKey.isBlank()) {
            // Key removed while listening: say so and stop instead of
            // listening on for nothing.
            stopAfterSpeech = true
            speakAndResume(
                "مفيش مفتاح متسجل دلوقتي، فهقفل وضع الخلفية. حط المفتاح من تاب More وشغلني تاني."
            )
            return
        }
        val persona = runCatching { Persona.valueOf(prefs.backgroundPersona) }
            .getOrDefault(Persona.KITTY)
        scope.launch(Dispatchers.Default) {
            val spoken = try {
                val riskyActions = mutableListOf<AlphaEngine.Action>()
                val cloud = AiClient(prefs).chatWithTools(
                    listOf(AiClient.ChatTurn("user", text)),
                    AlphaEngine.buildToolPrompt(persona, prefs, text),
                    ToolRegistry.schema()
                ) { calls ->
                    val confirmFirst = calls.filter { ToolRegistry.isDestructive(it.name) }
                    confirmFirst.forEach { call ->
                        ToolRegistry.toAction(call.name, call.args)?.let { riskyActions.add(it) }
                    }
                    calls.filterNot { ToolRegistry.isDestructive(it.name) }
                        .map { ToolRegistry.run(this@AssistantService, it.name, it.args) } +
                        confirmFirst.map { "⏳ ${it.name} مستني تأكيدك" }
                }
                val raw = (cloud as? AiClient.Result.Ok)?.text
                    ?: throw IllegalStateException("cloud unavailable")
                val (cleaned, parsed) = AlphaEngine.parseActions(raw)
                // Text-tag fallback: providers without function calling still
                // emit [[action]] tags, and those keep working.
                val tagRisky = parsed.filter { it.verb in AlphaEngine.DESTRUCTIVE_ACTIONS }
                val tagSafe = parsed - tagRisky.toSet()
                if (tagSafe.isNotEmpty()) {
                    AlphaEngine.executeActions(this@AssistantService, tagSafe)
                }
                val risky = riskyActions + tagRisky
                var spoken = AlphaEngine.sanitizeReply(cleaned, persona.displayName)
                    .ifBlank { "اتنفذ ✅" }
                if (risky.isNotEmpty()) {
                    pendingRisky = risky
                    val what = risky.joinToString(" و ") { a ->
                        when (a.verb) {
                            "call" -> "مكالمة ${a.arg}"
                            "whatsapp" -> "واتساب لـ ${a.arg}"
                            "sms" -> "رسالة لـ ${a.arg}"
                            "lock" -> "قفل الموبايل"
                            "power_menu" -> "قائمة الطاقة"
                            "forget_all" -> "مسح الذاكرة"
                            else -> a.verb
                        }
                    }
                    spoken = "$spoken الأمر ده فيه $what - متأكد أنفذه؟ قول أيوه أو لأ."
                }
                spoken
            } catch (e: Exception) {
                "مش قادر أوصل للسحابة دلوقتي. جرب تاني."
            }
            launch(Dispatchers.Main) { speakAndResume(spoken) }
        }
    }

    private fun speakAndResume(reply: String) {
        if (reply.isBlank()) {
            // VoiceManager never calls back for blank text - reopen the mic.
            clearBusy()
            if (stopAfterSpeech) stopSelf() else scheduleRelisten(400)
            return
        }
        val persona = runCatching { Persona.valueOf(prefs.backgroundPersona) }
            .getOrDefault(Persona.KITTY)
        stopListening()
        VoiceManager.speak(
            this, reply, persona,
            persona.voiceRate * prefs.voiceSpeed, persona.voicePitch
        )
    }

    /** One-shot explanation when background mode starts with no model. */
    private fun notifyNeedsModel() {
        val openIntent = PendingIntent.getActivity(
            this, 5,
            Intent(this, MoreActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Background mode needs a key")
            .setContentText("Add your cloud key in the More tab, then turn background mode on again.")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID + 1, notification)
        }
    }

    // ---------- VoiceManager.Listener (pause mic while speaking) ----------

    override fun onSpeechStart() {
        // The session stays open; the incoming audio is dropped instead. This
        // is the one thing that must never fail, so it is a flag, not a
        // close-and-reopen that can race with the capture thread.
        RawAudio.mute(true)
        runCatching { recognizer?.stopListening() }
        VoiceSession.listening = false
    }

    override fun onSpeechDone() {
        clearBusy()
        if (stopAfterSpeech) {
            stopSelf()
            return
        }
        // Audible cue: the mic is open again
        if (prefs.listeningBeep) VoiceManager.beep()
        if (prefs.rawAudioMode) {
            // Same session, unmuted: no reopen, no gap.
            RawAudio.mute(false)
            if (!RawAudio.isRunning()) startRawListening() else VoiceSession.listening = true
        } else {
            scheduleRelisten(300)
        }
    }

    override fun onDestroy() {
        instance = null
        active = false
        clearBusy()
        prefs.backgroundListening = false
        VoiceManager.listener = null
        VoiceManager.stop()
        // The raw capture owns the microphone directly: releasing it here is
        // what stops the mic when the service is switched off, so a stopped
        // service can never leave the mic open.
        runCatching { RawAudio.stop() }
        MicOwner.release("raw")
        MicOwner.release("service")
        runCatching { recognizer?.destroy() }
        recognizer = null
        super.onDestroy()
    }

    companion object {
        /** Live instance so a closing chat can hand the speech listener back. */
        @Volatile
        var instance: AssistantService? = null
            private set

        const val ACTION_STOP = "com.alphaai.assistant.action.STOP_LISTENING"

        /** Stops background listening from anywhere, without a crash if it is off. */
        fun stopNow(context: Context) {
            runCatching {
                context.stopService(Intent(context, AssistantService::class.java))
            }
        }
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
