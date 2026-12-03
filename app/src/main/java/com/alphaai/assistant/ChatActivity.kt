package com.alphaai.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.alphaai.assistant.databinding.ActivityChatBinding
import dev.ffmpegkit.llama.LlamaConfig
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private lateinit var prefs: Prefs
    private lateinit var aiClient: AiClient
    private lateinit var commands: CommandProcessor
    private lateinit var modelManager: ModelManager
    private val adapter = ChatAdapter()

    private var persona: Persona = Persona.KITTY
    private var tier: ModelCatalog.Tier? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private var askedAboutModel = false

    private var pendingRetryText: String? = null
    private var pendingPermission: String? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val permission = pendingPermission
            if (!granted) {
                addAiMessage(
                    if (isArabicUi()) "الإذن اترفض. تقدر تسمح بيه من إعدادات التطبيق."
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityChatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        aiClient = AiClient(prefs)
        commands = CommandProcessor(this)
        modelManager = ModelManager(this, prefs)

        persona = intent.getStringExtra(EXTRA_PERSONA)
            ?.let { name -> Persona.values().firstOrNull { it.name == name } }
            ?: Persona.KITTY
        tier = ModelCatalog.tierForRam(deviceRamBytes())

        binding.personaName.text = persona.displayName
        binding.personaAvatar.setImageResource(persona.avatarRes)
        refreshModelStatus()
        binding.personaStatus.setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
        }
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

        // Restore previous conversation with this character
        restoreHistory()

        if (adapter.itemCount == 0) {
            addAiMessage(greeting(), speak = false)
        }

        if (intent.getBooleanExtra(EXTRA_START_VOICE, false)) {
            binding.messageInput.postDelayed({ onMicClicked() }, 800)
        }

        // Offer the on-device model the first time a character is opened
        binding.messageInput.postDelayed({ maybeOfferModelDownload() }, 600)
    }

    override fun onResume() {
        super.onResume()
        refreshModelStatus()
    }

    // ---------- personas / greeting ----------

    private fun greeting(): String = when (persona) {
        Persona.STACY -> "Hi! I'm Stacy, your teacher for every school subject, in every language of Egypt. أهلاً! أنا ستايسي، معلمتك في كل المواد الدراسية وبكل لغات مصر 📚"
        Persona.ALPHA -> "Alpha here, your programming expert. Send me code, bugs or ideas. أنا ألفا، مبرمجك الشخصي - ابعتلي الكود أو الباج أو الفكرة 👨‍💻"
        Persona.NEXUS -> "Nexus online. Science and math, solved step by step. أنا نيكسوس، خبير العلوم والرياضيات - هنحل أي مسألة خطوة بخطوة 🧮"
        Persona.KITTY -> "Meow! I'm Kitty, here for fun chats and jokes - but always with correct facts. مياو! أنا كيتي، للكلام العادي والهزار، بس معلوماتي مظبوطة 🐾"
    }

    private fun refreshModelStatus() {
        val downloaded = modelManager.downloadedTier(persona)
        binding.personaStatus.text = when {
            downloaded != null -> "On-device: ${ModelCatalog.displayName(persona, downloaded)} ✓"
            prefs.apiKey.isNotBlank() -> "Cloud AI · tap for offline model"
            else -> "Tap to download offline model"
        }
        binding.personaStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (downloaded != null) android.R.color.holo_green_dark else R.color.text_secondary
            )
        )
    }

    // ---------- model download ----------

    private fun maybeOfferModelDownload() {
        if (askedAboutModel) return
        val currentTier = tier ?: return
        if (modelManager.isDownloaded(persona, currentTier)) return
        askedAboutModel = true

        val modelName = ModelCatalog.displayName(persona, currentTier)
        val size = ModelCatalog.formatSize(currentTier.totalBytes)
        AlertDialog.Builder(this)
            .setTitle("Download $modelName?")
            .setMessage(
                "To chat with ${persona.displayName} fully offline, the app downloads an " +
                    "on-device AI model from Hugging Face.\n\n" +
                    "Model: $modelName\n" +
                    "Size: $size\n" +
                    "Recommended for: ${currentTier.ramLabel}\n\n" +
                    "Download over Wi-Fi. You can also manage models anytime from the Models tab."
            )
            .setPositiveButton("Download") { _, _ -> startModelDownload(currentTier) }
            .setNeutralButton("Not now", null)
            .show()
    }

    private fun startModelDownload(currentTier: ModelCatalog.Tier) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
        }
        val statusText = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
            textSize = 13f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(progressBar)
            addView(statusText)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Downloading ${ModelCatalog.displayName(persona, currentTier)}")
            .setView(container)
            .setNegativeButton("Cancel") { _, _ -> downloadCancelled = true }
            .setCancelable(false)
            .create()
        downloadCancelled = false
        dialog.show()

        val total = currentTier.totalBytes
        lifecycleScope.launch {
            try {
                modelManager.download(persona, currentTier) { done, totalBytes ->
                    if (downloadCancelled) throw ModelDownloadException("cancelled")
                    runOnUiThread {
                        if (dialog.isShowing) {
                            progressBar.progress = ((done * 1000L) / totalBytes).toInt()
                            statusText.text =
                                "${ModelCatalog.formatSize(done)} / ${ModelCatalog.formatSize(totalBytes)}" +
                                    " (${(done * 100 / totalBytes)}%)"
                        }
                    }
                }
                if (downloadCancelled) {
                    runCatching { modelManager.deleteModel(persona, currentTier) }
                    dialog.dismiss()
                    addAiMessage("Download cancelled. ألغيت التحميل - تقدر تجرب تاني من تاب Models.")
                } else {
                    dialog.dismiss()
                    addAiMessage("✅ ${ModelCatalog.displayName(persona, currentTier)} downloaded! Now ${persona.displayName} works fully offline. اتم التحميل، دلوقتي أقدر أرد عليك من غير نت 🎉")
                    refreshModelStatus()
                }
            } catch (e: Exception) {
                dialog.dismiss()
                if (downloadCancelled) {
                    runCatching { modelManager.deleteModel(persona, currentTier) }
                    addAiMessage("Download cancelled.")
                } else {
                    addAiMessage(
                        "Model download failed (${e.javaClass.simpleName}). Check your " +
                            "connection and free storage, then try again from the Models tab. " +
                            "التحميل فشل - اتأكد من النت والمساحة وجرب تاني."
                    )
                }
            }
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
        // Each character has its own voice
        engine.setPitch(persona.voicePitch)
        engine.setSpeechRate(persona.voiceRate)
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
            persistHistory()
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

        val localTier = modelManager.downloadedTier(persona)
        if (prefs.preferLocal && localTier != null) {
            chatLocally(text, localTier)
        } else {
            chatWithApi()
        }
    }

    private fun chatLocally(text: String, localTier: ModelCatalog.Tier) {
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        val history = adapter.asTurns().dropLast(1).takeLast(6)
        val prompt = buildString {
            history.forEach { turn ->
                append(if (turn.role == "user") "User: " else "Assistant: ")
                append(turn.content)
                append('\n')
            }
            append("User: ").append(text).append('\n')
            append("Assistant:")
        }
        lifecycleScope.launch {
            try {
                val modelFile = modelManager.modelEntryFile(persona, localTier)
                val model = LlmEngine.ensureLoaded(
                    modelFile.absolutePath,
                    LlamaConfig(
                        contextSize = minOf(prefs.genContextSize, localTier.contextSize),
                        threads = prefs.genThreads,
                        temperature = prefs.genTemperature
                    )
                )
                val reply = LlmEngine.complete(
                    model, prompt, persona.systemPrompt, prefs.genMaxTokens
                )
                adapter.removeLastIfTyping()
                addAiMessage(
                    reply.ifBlank {
                        "(empty reply - try rephrasing) جرّب تعيد صياغة السؤال."
                    }
                )
                speak(adapter.lastText())
            } catch (e: Exception) {
                adapter.removeLastIfTyping()
                addAiMessage(
                    "Local model error (${e.javaClass.simpleName}). If this keeps " +
                        "happening, try a smaller model from the Models tab or use the " +
                        "cloud API. حصل خطأ في النموذج المحلي."
                )
            }
            persistHistory()
        }
    }

    private fun chatWithApi() {
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        val history = adapter.asTurns()
        lifecycleScope.launch {
            val reply = aiClient.chat(history, persona.systemPrompt)
            adapter.removeLastIfTyping()
            addAiMessage(reply)
            speak(reply)
            persistHistory()
            binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun addAiMessage(text: String, typing: Boolean = false, speak: Boolean = false) {
        adapter.add(ChatMessage(text, isUser = false, isTyping = typing))
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        if (!typing) persistHistory()
        if (speak) speak(text)
    }

    // ---------- history persistence ----------

    private fun persistHistory() {
        try {
            val arr = JSONArray()
            adapter.snapshot().takeLast(30).forEach { msg ->
                arr.put(JSONObject().put("u", msg.isUser).put("t", msg.text))
            }
            prefs.saveChatHistory(persona.name, arr.toString())
        } catch (e: Exception) {
            // history is best-effort
        }
    }

    private fun restoreHistory() {
        try {
            val arr = JSONArray(prefs.chatHistory(persona.name))
            val items = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(ChatMessage(o.getString("t"), o.getBoolean("u")))
            }
            adapter.restore(items)
        } catch (e: Exception) {
            // ignore corrupted history
        }
    }

    private fun deviceRamBytes(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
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

        @Volatile
        private var downloadCancelled = false
    }
}
