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

class ChatActivity : AppCompatActivity() {

    private lateinit var binding: ActivityChatBinding
    private lateinit var prefs: Prefs
    private lateinit var aiClient: AiClient
    private lateinit var commands: CommandProcessor
    private lateinit var modelManager: ModelManager
    private val adapter = ChatAdapter()

    private var persona: Persona = Persona.KITTY
    private var speechRecognizer: SpeechRecognizer? = null
    private var listening = false
    private var askedAboutModel = false
    private var downloadDialog: AlertDialog? = null
    private var downloadProgress: ProgressBar? = null
    private var downloadStatus: TextView? = null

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

        VoiceManager.init(this)
        initSpeechRecognizer()
        updateTtsIcon()

        binding.ttsToggle.setOnClickListener {
            prefs.ttsEnabled = !prefs.ttsEnabled
            if (!prefs.ttsEnabled) VoiceManager.stop()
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

        restoreHistory()

        if (adapter.itemCount == 0) {
            addAiMessage(greeting(), speak = false)
        }

        if (intent.getBooleanExtra(EXTRA_START_VOICE, false)) {
            binding.messageInput.postDelayed({ onMicClicked() }, 800)
        }

        binding.messageInput.postDelayed({ maybeOfferModelDownload() }, 600)
        observeDownloads()
    }

    override fun onResume() {
        super.onResume()
        refreshModelStatus()
    }

    // ---------- personas / greeting ----------

    private fun greeting(): String = when (persona) {
        Persona.STACY -> "أهلاً! أنا ستايسي، معلمتك في كل المواد الدراسية - علوم ورياضيات وكل حاجة - وبكل لغات مصر 📚 Hi! I'm Stacy, your teacher for every school subject."
        Persona.ALPHA -> "أنا ألفا، مبرمجك الشخصي - ابعتلي الكود أو الباج أو الفكرة 👨‍💻 Alpha here, your programming expert."
        Persona.NEXUS -> "أنا نيكسوس، خبير التكنولوجيا والأجهزة - موبايلات، كمبيوتر، تطبيقات، ونصايح شراء 📱 Nexus online, your tech and gadgets expert."
        Persona.KITTY -> "مياو! أنا كيتي، للكلام العادي والهزار - بس معلوماتي مظبوطة 🐾 Meow! I'm Kitty, here for fun chats and correct facts."
    }

    private fun refreshModelStatus() {
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        binding.personaStatus.text = when {
            model != null -> "On-device: ${model.displayName} ✓"
            prefs.apiKey.isNotBlank() -> "Cloud AI · tap for offline model"
            else -> "Tap to download offline model"
        }
        binding.personaStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (model != null) android.R.color.holo_green_dark else R.color.text_secondary
            )
        )
    }

    // ---------- model download (via background service) ----------

    private fun maybeOfferModelDownload() {
        if (askedAboutModel) return
        if (modelManager.activeModel() != null || modelManager.anyDownloadedModel() != null) return
        askedAboutModel = true

        val recommended = ModelCatalog.recommendedFor(deviceRamBytes())
        val size = ModelCatalog.formatSize(recommended.totalBytes)
        AlertDialog.Builder(this)
            .setTitle("Download ${recommended.displayName}?")
            .setMessage(
                "To chat fully offline, Alpha AI downloads one on-device model " +
                    "from Hugging Face. It works with every character.\n\n" +
                    "Model: ${recommended.displayName} (${recommended.quant})\n" +
                    "Size: $size\n" +
                    "Recommended for: ${recommended.ramLabel}\n\n" +
                    "The download keeps running in the background even if you " +
                    "leave the app, and resumes if it gets interrupted. " +
                    "Manage everything in the Models tab."
            )
            .setPositiveButton("Download") { _, _ ->
                DownloadService.start(this, recommended.id)
                showDownloadProgressDialog(recommended.id)
            }
            .setNeutralButton("Not now", null)
            .show()
    }

    private fun showDownloadProgressDialog(targetId: String) {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
        }
        val status = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
            textSize = 13f
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(bar)
            addView(status)
        }
        downloadProgress = bar
        downloadStatus = status
        downloadDialog = AlertDialog.Builder(this)
            .setTitle("Downloading ${modelManager.targetLabel(targetId)}")
            .setView(container)
            .setNegativeButton("Hide", null)
            .setNeutralButton("Cancel download") { _, _ -> DownloadService.cancel(this) }
            .setCancelable(false)
            .create()
        downloadDialog?.show()
    }

    private fun observeDownloads() {
        lifecycleScope.launch {
            DownloadBus.state.collect { state ->
                if (state == null) return@collect
                if (downloadDialog?.isShowing == true) {
                    downloadProgress?.progress =
                        ((state.bytesDone * 1000L) / maxOf(state.bytesTotal, 1)).toInt()
                    downloadStatus?.text =
                        "${ModelCatalog.formatSize(state.bytesDone)} / " +
                            "${ModelCatalog.formatSize(state.bytesTotal)} " +
                            "(${(state.bytesDone * 100 / maxOf(state.bytesTotal, 1))}%)"
                }
                when (state.status) {
                    DownloadBus.Status.DONE -> {
                        downloadDialog?.dismiss()
                        if (state.targetId != ModelCatalog.VOICE_ID) {
                            if (prefs.activeModelId == null) prefs.activeModelId = state.targetId
                            addAiMessage("✅ ${state.label} اتم التحميل! دلوقتي أقدر أرد عليك من غير نت 🎉")
                        } else {
                            addAiMessage("✅ الصوت الجديد اتم تحميله! جربني دلوقتي 🎙️")
                        }
                        refreshModelStatus()
                    }
                    DownloadBus.Status.ERROR -> {
                        downloadDialog?.dismiss()
                        addAiMessage(
                            "التحميل فشل - اتأكد من النت والمساحة وجرب تاني من تاب Models. " +
                                "(Download failed: ${state.error ?: "unknown"})"
                        )
                    }
                    DownloadBus.Status.CANCELLED -> {
                        downloadDialog?.dismiss()
                    }
                    DownloadBus.Status.RUNNING -> Unit
                }
            }
        }
    }

    // ---------- voice input ----------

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

        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        if (prefs.preferLocal && model != null) {
            chatLocally(text, model)
        } else {
            chatWithApi()
        }
    }

    private fun chatLocally(text: String, model: ModelCatalog.LocalModel) {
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
                val llm = LlmEngine.ensureLoaded(
                    modelManager.modelFile(model.id).absolutePath,
                    LlamaConfig(
                        contextSize = minOf(prefs.genContextSize, model.contextSize),
                        threads = prefs.genThreads,
                        temperature = prefs.genTemperature
                    )
                )
                // The model is shared; the character comes from its system prompt.
                val reply = LlmEngine.complete(
                    llm, prompt, persona.systemPrompt, prefs.genMaxTokens
                )
                adapter.removeLastIfTyping()
                addAiMessage(
                    reply.ifBlank { "(empty reply - جرّب تعيد صياغة السؤال)" },
                    speak = true
                )
            } catch (e: Exception) {
                adapter.removeLastIfTyping()
                addAiMessage(
                    "حصل خطأ في النموذج المحلي (${e.javaClass.simpleName}). جرب نموذج " +
                        "أصغر من تاب Models أو استخدم الـ cloud API."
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
            addAiMessage(reply, speak = true)
            persistHistory()
            binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        }
    }

    private fun speak(text: String) {
        if (!prefs.ttsEnabled) return
        VoiceManager.speak(this, text, persona, persona.voiceRate, persona.voicePitch)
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
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PERSONA = "extra_persona"
        const val EXTRA_START_VOICE = "extra_start_voice"
    }
}
