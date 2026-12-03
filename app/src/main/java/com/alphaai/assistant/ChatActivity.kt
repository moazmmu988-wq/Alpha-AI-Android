package com.alphaai.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.alphaai.assistant.databinding.ActivityChatBinding
import kotlinx.coroutines.launch
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private lateinit var prefs: Prefs
    private lateinit var aiClient: AiClient
    private lateinit var commands: CommandProcessor
    private val adapter = ChatAdapter()

    private var persona: Persona = Persona.ALPHA
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false

    private var pendingRetryText: String? = null
    private var startVoiceWhenReady = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val permission = pendingPermission
            if (!granted) {
                addAiMessage(
                    if (isArabicUi()) "مشكلة: الإذن اترفض. تقدر تسمح بيه من إعدادات التطبيق."
                    else "Permission denied. You can allow it from the app settings."
                )
                return@registerForActivityResult
            }
            when (permission) {
                Manifest.permission.RECORD_AUDIO -> startListening()
                else -> pendingRetryText?.let { handleUserText(it, isRetry = true) }
            }
            pendingRetryText = null
        }

    private var pendingPermission: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        aiClient = AiClient(prefs)
        commands = CommandProcessor(this)

        persona = intent.getStringExtra(EXTRA_PERSONA)
            ?.let { name -> Persona.values().firstOrNull { it.name == name } }
            ?: Persona.ALPHA
        startVoiceWhenReady = intent.getBooleanExtra(EXTRA_START_VOICE, false)

        binding.personaName.text = persona.displayName
        binding.personaStatus.text = getString(R.string.online)
        binding.personaAvatar.setImageResource(persona.avatarRes)
        binding.backButton.setOnClickListener { finish() }

        binding.chatRecycler.layoutManager =
            LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.chatRecycler.adapter = adapter

        initTts()
        initSpeechRecognizer()
        updateTtsIcon()

        binding.ttsToggle.setOnClickListener {
            prefs.ttsEnabled = !prefs.ttsEnabled
            if (!prefs.ttsEnabled) tts?.stop()
            updateTtsIcon()
        }

        binding.sendButton.setOnClickListener {
            val text = binding.messageInput.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                binding.messageInput.setText("")
                handleUserText(text, isRetry = false)
            }
        }

        binding.micButton.setOnClickListener { onMicClicked() }

        // Greeting
        addAiMessage(
            when (persona) {
                Persona.STACY -> "Hi! I'm Stacy, your smart teacher. Ask me anything you want to learn. أهلاً! أنا ستايسي، اسألني أي حاجة عايز تتعلمها 📚"
                Persona.NEXUS -> "Nexus here. Hit me with your tech problems. أنا نيكسوس، خبيرك التقني - ورّيني المشكلة 👨‍💻"
                Persona.CATBOT -> "Meow! I'm Catbot, half cat half robot, fully at your service. مياو! أنا كاتبوت، نصي قطة ونصي روبوت، اسألني أي حاجة 🐾"
                Persona.ALPHA -> "Hey! I'm Alpha, your personal assistant. Try: \"set an alarm for 7 am\", \"open YouTube\" or just chat with me. أهلاً! أنا ألفا، مساعدك الشخصي. جرّب تقولي: اعملي منبه الساعة 7، افتح يوتيوب، أو كلمّني عادي 💙"
            }
        )

        if (startVoiceWhenReady) {
            binding.messageInput.postDelayed({ onMicClicked() }, 800)
        }
    }

    // ---------- voice ----------

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
        }
    }

    private fun speak(text: String) {
        if (!prefs.ttsEnabled || !ttsReady) return
        val engine = tts ?: return
        engine.language = if (text.any { it in '\u0600'..'\u06FF' }) {
            Locale("ar", "EG")
        } else {
            Locale.US
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alpha_reply")
    }

    private fun initSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            binding.micButton.isEnabled = false
            binding.micButton.alpha = 0.4f
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    binding.micButton.alpha = 1.0f
                    binding.messageInput.hint = getString(R.string.listening)
                }

                override fun onResults(results: Bundle?) {
                    stopListeningUi()
                    val matches = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        handleUserText(text, isRetry = false)
                    }
                }

                override fun onError(error: Int) {
                    stopListeningUi()
                    if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) {
                        toast(if (isArabicUi()) "مسمعتش حاجة، جرّب تاني" else "I didn't catch that, try again")
                    }
                }

                override fun onEndOfSpeech() = stopListeningUi()
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun onMicClicked() {
        if (listening) {
            speechRecognizer?.stopListening()
            stopListeningUi()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingPermission = Manifest.permission.RECORD_AUDIO
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startListening()
    }

    private fun startListening() {
        val recognizer = speechRecognizer ?: run {
            toast(if (isArabicUi()) "التعرف الصوتي مش متاح على الجهاز ده" else "Speech recognition is not available on this device")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, prefs.voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        listening = true
        recognizer.startListening(intent)
        binding.micButton.alpha = 1.0f
        binding.messageInput.hint = getString(R.string.listening)
    }

    private fun stopListeningUi() {
        listening = false
        binding.micButton.alpha = 0.85f
        binding.messageInput.hint = getString(R.string.type_message)
    }

    private fun updateTtsIcon() {
        binding.ttsToggle.setImageResource(
            if (prefs.ttsEnabled) R.drawable.ic_volume else R.drawable.ic_volume_off
        )
    }

    // ---------- chat flow ----------

    private fun handleUserText(text: String, isRetry: Boolean) {
        if (!isRetry) {
            adapter.add(ChatMessage(text, isUser = true))
            binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        }

        // Offline device commands first
        val result = commands.process(text)
        if (result.handled) {
            if (result.needsPermission != null) {
                pendingPermission = result.needsPermission
                pendingRetryText = result.retryText ?: text
                addAiMessage(result.reply)
                permissionLauncher.launch(result.needsPermission)
                return
            }
            addAiMessage(result.reply)
            speak(result.reply)
            return
        }

        // AI chat
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        val history = adapter.asTurns()
        lifecycleScope.launch {
            val reply = aiClient.chat(history, persona.systemPrompt)
            adapter.removeLastIfTyping()
            addAiMessage(reply)
            speak(reply)
            binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun addAiMessage(text: String, typing: Boolean = false) {
        adapter.add(ChatMessage(text, isUser = false, isTyping = typing))
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
    }

    private fun isArabicUi(): Boolean = prefs.voiceLanguage.startsWith("ar")

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PERSONA = "extra_persona"
        const val EXTRA_START_VOICE = "extra_start_voice"
    }
}
