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
    private var voiceMissingNotified = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var listening = false
    private var askedAboutModel = false
    private var downloadDialog: AlertDialog? = null
    private var downloadProgress: ProgressBar? = null
    private var downloadStatus: TextView? = null

    private var pendingRetryText: String? = null
    private var chatVoiceListener: VoiceManager.Listener? = null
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

        adapter.fontScale = prefs.chatFontScale
        adapter.onRevealTick = { scrollToBottom() }
        adapter.onStar = { msg ->
            prefs.addFavorite(persona.name, msg.isUser, msg.text)
            toast(if (isArabicUi()) "اتحفظت في المفضلة ⭐" else "Starred ⭐")
        }
        adapter.onSpeak = { msg ->
            VoiceManager.speak(
                this, msg.text, persona,
                persona.voiceRate * prefs.voiceSpeed, persona.voicePitch
            )
        }
        // If the phone has no voice for the requested language, say it once
        // instead of answering in silence (Google TTS ships no Arabic voice).
        VoiceManager.onVoiceMissing = { arabic ->
            if (arabic && !voiceMissingNotified) {
                voiceMissingNotified = true
                toast(
                    "مفيش صوت عربي متحمّل على الجهاز، فالرد بيطلع مكتوب بس. " +
                        "نزّل Arabic من إعدادات محرك الصوت (Samsung TTS فيه عربي)."
                )
            }
        }
        adapter.onRegenerate = { regenerate() }
        adapter.onQuote = { msg ->
            // Quote just enough to give the model context, not a wall of text
            val snippet = msg.text.replace("\n", " ").take(180)
            val prefix = if (msg.isUser) "" else "${persona.displayName}: "
            binding.messageInput.setText("> $prefix$snippet\n\n")
            binding.messageInput.setSelection(binding.messageInput.text?.length ?: 0)
            binding.messageInput.requestFocus()
        }
        adapter.onEditResend = { msg ->
            binding.messageInput.setText(msg.text)
            binding.messageInput.setSelection(msg.text.length)
        }

        binding.sendButton.setOnClickListener {
            if (prefs.hapticsEnabled) {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            }
            sendTypedMessage()
        }
        // Long-press send: this one message is answered on the phone only.
        binding.sendButton.setOnLongClickListener {
            if (prefs.hapticsEnabled) {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            }
            localOnlyNext = true
            toast("الرسالة دي هتترد من على الجهاز بس 📱")
            sendTypedMessage()
            true
        }
        // Send on the keyboard's Enter/Send key too
        binding.messageInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) {
                sendTypedMessage()
                true
            } else false
        }

        binding.micButton.setOnClickListener {
            if (prefs.hapticsEnabled) {
                it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            }
            onMicClicked()
        }

        binding.newChatButton.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(if (isArabicUi()) "شات جديد؟" else "New chat?")
                .setMessage(
                    if (isArabicUi()) "المحادثة الحالية هتتمسح من هنا."
                    else "The current conversation will be cleared."
                )
                .setPositiveButton(if (isArabicUi()) "امسح وابدا من جديد" else "Clear & start new") { _, _ ->
                    prefs.clearChatHistory(persona.name)
                    adapter.restore(emptyList())
                    addAiMessage(greeting(), speak = false)
                    buildSuggestions()
                }
                .setNegativeButton(if (isArabicUi()) "لأ" else "Cancel", null)
                .show()
        }
        binding.stopSpeakButton.setOnClickListener { VoiceManager.stop() }
        binding.regenerateButton.setOnClickListener { regenerate() }
        binding.chatMenuButton.setOnClickListener { showChatMenu() }

        // Tap the avatar to switch character without leaving the chat
        binding.personaAvatar.setOnClickListener { showPersonaPicker() }

        // Speaking indicator in the status line (only while this chat owns
        // the listener - background mode gets it back when the chat closes)
        chatVoiceListener = object : VoiceManager.Listener {
            override fun onSpeechStart() {
                binding.personaStatus.text = if (isArabicUi()) "بتكلم… 🔊" else "Speaking… 🔊"
            }

            override fun onSpeechDone() {
                refreshModelStatus()
            }
        }
        VoiceManager.listener = chatVoiceListener

        // Optional warmup: preload the model so the first reply is fast
        if (prefs.warmupModel) {
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                AlphaEngine.warmup(this@ChatActivity, modelManager, prefs)
            }
        }

        if (prefs.keepScreenOn) {
            binding.root.keepScreenOn = true
        }

        // Show engine loading state in the status line
        lifecycleScope.launch {
            AlphaEngine.loadState.collect { state ->
                if (state == AlphaEngine.LoadState.LOADING) {
                    binding.personaStatus.text = "Loading model… ⏳"
                    binding.personaStatus.setTextColor(
                        ContextCompat.getColor(this@ChatActivity, R.color.text_secondary)
                    )
                } else {
                    refreshModelStatus()
                }
            }
        }

        restoreHistory()
        restoreDraft()

        if (adapter.itemCount == 0) {
            addAiMessage(greeting(), speak = false)
        }
        buildSuggestions()

        if (intent.getBooleanExtra(EXTRA_START_VOICE, false)) {
            binding.messageInput.postDelayed({ onMicClicked() }, 800)
        }

        binding.messageInput.postDelayed({ maybeOfferModelDownload() }, 600)
        binding.messageInput.postDelayed({ maybeSuggestBiggerModel() }, 1800)
        observeDownloads()
    }

    override fun onResume() {
        super.onResume()
        refreshModelStatus()
    }

    // ---------- personas / greeting ----------

    private fun sendTypedMessage() {
        val text = binding.messageInput.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) {
            binding.messageInput.setText("")
            prefs.setDraft(persona.name, "")
            handleUserText(text, isRetry = false, fromVoice = false)
        }
    }

    // ---------- chat options menu ----------

    private fun showChatMenu() {
        val ar = isArabicUi()
        val items = arrayOf(
            if (ar) "بحث في المحادثة 🔎" else "Search this chat 🔎",
            if (ar) "المفضلة ⭐" else "Starred messages ⭐",
            if (ar) "تصدير المحادثة كملف 📄" else "Export chat as file 📄",
            if (ar) (if (continuousDictation) "الإملاء المستمر: شغال 🎙️" else "الإملاء المستمر: مقفول 🎙️")
            else (if (continuousDictation) "Continuous dictation: on 🎙️" else "Continuous dictation: off 🎙️"),
            if (ar) "مشاركة المحادثة 📤" else "Share conversation 📤",
            if (ar) "إحصائيات المحرك ⚡" else "Engine stats ⚡",
            if (prefs.voiceLanguage == "ar-EG") "Voice input: عربي (tap for English)" else "Voice input: English (اضغط للعربي)",
            if (ar) (if (prefs.autoScroll) "التمرير التلقائي: شغال" else "التمرير التلقائي: مقفول")
            else (if (prefs.autoScroll) "Auto-scroll: on" else "Auto-scroll: off"),
            if (ar) "حجم الخط: ${(prefs.chatFontScale * 100).toInt()}%" else "Font size: ${(prefs.chatFontScale * 100).toInt()}%",
            if (ar) "قوالب سريعة ✍️" else "Quick templates ✍️",
            if (ar) "الأوامر الصوتية 🗣️" else "Voice commands 🗣️",
            if (ar) "تبديل الموديل 🔄" else "Switch model 🔄",
            if (ar) (if (prefs.quickMode) "وضع السرعة: شغال ⚡" else "وضع السرعة: مقفول ⚡")
            else (if (prefs.quickMode) "Quick mode: on ⚡" else "Quick mode: off ⚡"),
            if (ar) "اسكت / وقف الكلام 🔇" else "Stop speaking 🔇",
            if (ar) "امسح المحادثة دي 🗑️" else "Clear this chat 🗑️",
            if (ar) "طول الرد: " + when (prefs.replyLength) {
                "short" -> "قصير"
                "long" -> "مفصل"
                else -> "عادي"
            } else "Answer length: ${prefs.replyLength}",
            if (ar) (if (prefs.chatLocalOnly) "الشات ده على الجهاز بس: شغال 🔒"
                else "الشات ده على الجهاز بس: مقفول 🔒")
            else (if (prefs.chatLocalOnly) "This chat: on-device only 🔒"
                else "This chat: cloud allowed 🔒")
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (ar) "خيارات الشات" else "Chat options")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> searchInChat()
                    1 -> showFavorites()
                    2 -> exportChatToFile()
                    3 -> {
                        continuousDictation = !continuousDictation
                        toast(
                            if (continuousDictation) "الإملاء المستمر شغال - هيفضل يسمع لحد ما توقفه"
                            else "الإملاء المستمر مقفول"
                        )
                    }
                    4 -> shareConversation()
                    5 -> showEngineStats()
                    6 -> {
                        prefs.voiceLanguage = if (prefs.voiceLanguage == "ar-EG") "en-US" else "ar-EG"
                        toast(
                            if (prefs.voiceLanguage == "ar-EG") "التعرف الصوتي: عربي"
                            else "Voice input: English"
                        )
                    }
                    7 -> prefs.autoScroll = !prefs.autoScroll
                    9 -> showQuickTemplates()
                    10 -> showVoiceCommandsHelp()
                    11 -> showModelSwitcher()
                    15 -> {
                        prefs.replyLength = when (prefs.replyLength) {
                            "short" -> "normal"
                            "normal" -> "long"
                            else -> "short"
                        }
                        toast(
                            if (ar) "طول الرد: " + when (prefs.replyLength) {
                                "short" -> "قصير"
                                "long" -> "مفصل"
                                else -> "عادي"
                            } else "Answer length: ${prefs.replyLength}"
                        )
                    }
                    16 -> {
                        prefs.chatLocalOnly = !prefs.chatLocalOnly
                        toast(
                            if (prefs.chatLocalOnly)
                                "الشات ده مش هيطلع من الموبايل خلاص 🔒 (اضغط تاني للعكس)"
                            else "الشات ده رجع يستخدم السحابة لما تكون متاحة"
                        )
                    }
                    13 -> {
                        VoiceManager.stop()
                        toast(if (ar) "وقفت الكلام" else "Stopped speaking")
                    }
                    14 -> {
                        androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle(if (ar) "مسح المحادثة" else "Clear chat")
                            .setMessage(
                                if (ar) "هتمسح كل رسايل ${persona.displayName}؟ مش هينفع ترجع."
                                else "Delete every message with ${persona.displayName}?"
                            )
                            .setPositiveButton(if (ar) "امسح" else "Clear") { _, _ ->
                                prefs.clearChatHistory(persona.name)
                                adapter.restore(emptyList())
                                addAiMessage(greeting(), speak = false)
                                toast(if (ar) "اتمسحت" else "Cleared")
                            }
                            .setNegativeButton(if (ar) "إلغاء" else "Cancel", null)
                            .show()
                    }
                    12 -> {
                        prefs.quickMode = !prefs.quickMode
                        toast(
                            if (prefs.quickMode)
                                "وضع السرعة شغال: ردود أقصر وأسرع بكتير"
                            else "وضع السرعة مقفول: ردود أطول وأدق"
                        )
                    }
                    8 -> {
                        // Cycle 100% → 115% → 130% → 85% → 100%
                        val next = when {
                            prefs.chatFontScale < 1.0f -> 1.0f
                            prefs.chatFontScale < 1.15f -> 1.15f
                            prefs.chatFontScale < 1.30f -> 1.30f
                            else -> 0.85f
                        }
                        prefs.chatFontScale = next
                        adapter.fontScale = next
                        toast("${(next * 100).toInt()}%")
                    }
                }
            }
            .show()
    }

    private fun shareConversation() {
        val transcript = buildString {
            append("Alpha AI - ").append(persona.displayName).append("\n\n")
            adapter.snapshot().forEach { msg ->
                append(if (msg.isUser) "أنا: " else "${persona.displayName}: ")
                append(msg.text).append("\n\n")
            }
        }
        runCatching {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, transcript)
                    },
                    if (isArabicUi()) "مشاركة المحادثة" else "Share conversation"
                )
            )
        }
    }

    private fun showEngineStats() {
        val replies = prefs.totalRepliesGenerated
        val avg = if (replies > 0) prefs.totalTokSec / replies else 0f
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⚡ Alpha Engine")
            .setMessage(
                buildString {
                    append("Model: ").append(model?.displayName ?: "none (cloud or not downloaded)").append("\n")
                    append("Replies generated: ").append(replies).append("\n")
                    if (avg > 0f) {
                        append("Average speed: ")
                            .append(String.format(java.util.Locale.US, "%.1f", avg))
                            .append(" tok/s\n")
                    }
                    append("Context: ").append(prefs.genContextSize)
                    append(" · Threads: ")
                    append(if (prefs.autoThreads) "auto" else prefs.genThreads)
                    append("\nEngine state: ").append(AlphaEngine.loadState.value)
                }
            )
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showPersonaPicker() {
        val names = Persona.values().map { "${it.displayName} - ${it.role}" }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isArabicUi()) "اختار الشخصية" else "Choose character")
            .setItems(names) { _, which ->
                val chosen = Persona.values()[which]
                if (chosen != persona) {
                    startActivity(
                        Intent(this, ChatActivity::class.java)
                            .putExtra(EXTRA_PERSONA, chosen.name)
                    )
                    finish()
                }
            }
            .show()
    }

    // ---------- suggestion chips ----------

    private fun suggestionsFor(persona: Persona): List<String> = when (persona) {
        Persona.STACY -> listOf("اشرحلي نظرية فيثاغورس", "عايز أذاكر علوم", "سؤال رياضيات صعب")
        Persona.ALPHA -> listOf("اكتبلي كود بايثون", "عندي باج في الكود", "اشرحلي recursion")
        Persona.NEXUS -> listOf("أحسن موبايل بـ 10 آلاف جنيه", "موبايلي بيسخن، إيه الحل؟", "قارنلي بين موبايلين")
        Persona.KITTY -> listOf("احكيلي نكتة", "إيه أخبارك؟", "سؤال عشوائي 🎲")
    }

    private fun buildSuggestions() {
        binding.suggestionRow.removeAllViews()
        // Only show while the conversation is just the greeting
        if (adapter.itemCount > 1) {
            binding.suggestionScroll.visibility = android.view.View.GONE
            return
        }
        binding.suggestionScroll.visibility = android.view.View.VISIBLE
        val density = resources.displayMetrics.density
        suggestionsFor(persona).forEach { suggestion ->
            val chip = android.widget.TextView(this).apply {
                text = suggestion
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_primary))
                textSize = 13f
                setBackgroundResource(R.drawable.bg_card_glass)
                val h = (14 * density).toInt()
                val v = (8 * density).toInt()
                setPadding(h, v, h, v)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
                setOnClickListener {
                    binding.suggestionScroll.visibility = android.view.View.GONE
                    handleUserText(suggestion, isRetry = false, fromVoice = false)
                }
            }
            binding.suggestionRow.addView(chip)
        }
    }

    private fun greeting(): String {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val tod = if (hour in 5..11) "صباح الخير! " else if (hour in 17..23) "مساء الخير! " else ""
        return tod + when (persona) {
        Persona.STACY -> "أهلاً! أنا ستايسي، معلمتك في كل المواد الدراسية - علوم ورياضيات وكل حاجة - وبكل لغات مصر 📚\nHi! I'm Stacy, your teacher for every school subject."
        Persona.ALPHA -> "أنا ألفا، مبرمجك الشخصي - ابعتلي الكود أو الباج أو الفكرة 👨‍💻\nAlpha here, your programming expert."
        Persona.NEXUS -> "أنا نيكسوس، خبير التكنولوجيا والأجهزة - موبايلات، كمبيوتر، تطبيقات، ونصايح شراء 📱\nNexus online, your tech and gadgets expert."
        Persona.KITTY -> "مياو! أنا كيتي، للكلام العادي والهزار - بس معلوماتي مظبوطة 🐾\nMeow! I'm Kitty, here for fun chats and correct facts."
        }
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

    /**
     * The 0.5B model runs, but its Egyptian Arabic is weak. Say so once and
     * offer the 1.5B, the smallest model that actually sounds right.
     */
    private fun maybeSuggestBiggerModel() {
        if (prefs.tinyModelHintShown) return
        val active = modelManager.activeModel() ?: return
        if (active.totalBytes > 600_000_000L) return
        prefs.tinyModelHintShown = true
        AlertDialog.Builder(this)
            .setTitle("ملاحظة على جودة الردود 💡")
            .setMessage(
                "الموديل الحالي (${active.displayName}) بيشتغل على أي موبايل، بس حجمه صغير " +
                    "فردهوده بالعربي المصري بتكون ضعيفة وساعات يرد إنجليزي.\n\n" +
                    "موديل Qwen2.5 1.5B (895MB) هو أصغر موديل بيرد عربي مصري كويس، " +
                    "وموبايلك 6 جيجا يشيله عادي. تحب تنزّله؟"
            )
            .setPositiveButton("نزّل 1.5B") { _, _ ->
                DownloadService.start(this, "m1")
                showDownloadProgressDialog("m1")
            }
            .setNegativeButton("مش دلوقتي", null)
            .show()
    }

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
            val collectorStartedAt = System.currentTimeMillis()
            DownloadBus.state.collect { state ->
                if (state == null) return@collect
                // The bus replays its last value to every new collector -
                // ignore terminal states published before this screen opened
                // (stale "download finished" events from an older session).
                if (state.status != DownloadBus.Status.RUNNING &&
                    state.publishedAt < collectorStartedAt - 2000
                ) {
                    return@collect
                }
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
                            val downloadedModel = ModelCatalog.modelById(state.targetId)
                            // Only auto-activate a model this phone can safely
                            // run - auto-activating a too-heavy model was the
                            // main reason the app crashed after downloads.
                            val fits = downloadedModel != null &&
                                AlphaEngine.modelFitsDevice(this@ChatActivity, downloadedModel)
                            if (prefs.activeModelId == null && fits) {
                                prefs.activeModelId = state.targetId
                                addAiMessage("✅ ${state.label} اتم التحميل! دلوقتي أقدر أرد عليك من غير نت 🎉")
                            } else if (!fits) {
                                val recommended = ModelCatalog.recommendedFor(deviceRamBytes())
                                addAiMessage(
                                    "✅ ${state.label} اتم التحميل، بس النموذج ده تقيل على رام " +
                                        "موبايلك وممكن يقفل التطبيق. الأنسب ليك: " +
                                        "${recommended.displayName} - نزله من تاب Models وهيتفعل لوحده 💡"
                                )
                            } else {
                                addAiMessage("✅ ${state.label} اتم التحميل! فعله من تاب Models لو عايز تستخدمه.")
                            }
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
                    val matches = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim().orEmpty()
                    if (continuousDictation && listening) {
                        // Keep listening: append the segment, start the next one
                        if (text.isNotEmpty()) {
                            val existing = binding.messageInput.text?.toString().orEmpty()
                            val merged = if (existing.isEmpty()) text else "$existing $text"
                            binding.messageInput.setText(merged)
                            binding.messageInput.setSelection(merged.length)
                        }
                        binding.messageInput.postDelayed({ startListening() }, 300)
                        return
                    }
                    stopListeningUi()
                    binding.messageInput.setText("")
                    if (text.isNotEmpty()) {
                        handleUserText(text, isRetry = false, fromVoice = true)
                    }
                }

                override fun onError(error: Int) {
                    if (continuousDictation && listening &&
                        (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    ) {
                        // Silence does not end continuous dictation
                        binding.messageInput.postDelayed({ startListening() }, 400)
                        return
                    }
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
                override fun onPartialResults(partialResults: Bundle?) {
                    // Live dictation: show the partial text in the input field
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull() ?: return
                    binding.messageInput.setText(partial)
                    binding.messageInput.setSelection(partial.length)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun onMicClicked() {
        if (listening) {
            continuousDictation = false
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

    private var lastInputWasVoice = false

    /** Set by long-pressing send: this one message never leaves the phone. */
    private var localOnlyNext = false

    /** When on, the mic keeps listening and appending text until tapped off. */
    private var continuousDictation = false

    private fun handleUserText(text: String, isRetry: Boolean, fromVoice: Boolean = true) {
        lastInputWasVoice = fromVoice
        if (!isRetry) {
            adapter.add(ChatMessage(text, isUser = true))
            persistHistory()
            binding.suggestionScroll.visibility = android.view.View.GONE
            scrollToBottom()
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
        // Three tiers: this message/chat pinned to the phone, then cloud,
        // then the phone model again when the cloud refuses or is offline.
        val pinned = localOnlyNext || prefs.chatLocalOnly
        localOnlyNext = false
        when {
            pinned -> if (model != null) {
                chatLocally(text, model)
            } else {
                addAiMessage(
                    "مفيش موديل على الجهاز، وانت قافل السحابة. نزّل موديل من تاب Models."
                )
            }
            model != null && prefs.preferLocal -> chatLocally(text, model)
            prefs.apiKey.isNotBlank() -> chatCloud(text, model)
            model != null -> chatLocally(text, model)
            else -> chatCloud(text, null)
        }
    }

    /** Status line while a reply is being generated + slow-reply advisory. */
    private var thinkingJob: kotlinx.coroutines.Job? = null

    private fun startThinkingUi() {
        binding.personaStatus.text = if (isArabicUi()) "بيفكر… 🤔" else "Thinking… 🤔"
        binding.personaStatus.setTextColor(
            ContextCompat.getColor(this, R.color.text_secondary)
        )
        thinkingJob?.cancel()
        val startedAt = System.currentTimeMillis()
        thinkingJob = lifecycleScope.launch {
            // Live elapsed timer: on-device inference takes seconds, and a
            // moving counter reads as progress, not a hang
            while (true) {
                kotlinx.coroutines.delay(1_000)
                val secs = (System.currentTimeMillis() - startedAt) / 1000
                binding.personaStatus.text = when {
                    secs < 45 ->
                        (if (isArabicUi()) "بيفكر… 🤔 " else "Thinking… 🤔 ") + "${secs}s"
                    else ->
                        (if (isArabicUi()) "لسه بفكر… النموذج بيرد ببطء ⏳ " else "Still thinking… ⏳ ") + "${secs}s"
                }
            }
        }
    }

    private fun stopThinkingUi() {
        thinkingJob?.cancel()
        thinkingJob = null
        refreshModelStatus()
    }

    private var lastUserText: String? = null

    private fun chatLocally(text: String, model: ModelCatalog.LocalModel) {
        lastUserText = text
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        val history = adapter.asTurns().dropLast(1)
        lifecycleScope.launch {
            startThinkingUi()
            // Foreground service + wake lock: without it the system may kill
            // the process mid-generation on a low-memory phone.
            InferenceGuardService.start(this@ChatActivity)
            try {
                val reply = AlphaEngine.chat(
                    this@ChatActivity, modelManager, model, history, text, persona, prefs
                )
                stopThinkingUi()
                adapter.removeLastIfTyping()
                if (reply.usedModelName != null) {
                    addAiMessage("ℹ️ النموذج اللي اخترته تقيل على الرام دلوقتي، فرديت عليك بـ ${reply.usedModelName}.")
                }
                val spoken = reply.spokenText.ifBlank { "اتنفذ يا برنس ✅" }
                val speedNote =
                    if (reply.tokensPerSecond > 0f)
                        "\n\n⚡ ${String.format(java.util.Locale.US, "%.1f", reply.tokensPerSecond)} tok/s"
                    else ""
                addAiMessageRevealed(spoken + speedNote, source = "📱 على الجهاز")
                speak(spoken)
                buildFollowups(spoken)
                if (AlphaEngine.lastBatterySaver) {
                    addAiMessage("🔋 البطارية ضعيفة، فاشتغلت بوضع توفير الطاقة (أبطأ شوية بس بيوفر).")
                }
                if (reply.actions.isNotEmpty()) {
                    confirmThenExecute(reply.actions)
                }
            } catch (e: AlphaEngine.TooHeavyException) {
                stopThinkingUi()
                adapter.removeLastIfTyping()
                addAiMessage("⚠️ ${e.message}")
                // Let HIM decide: offer to load it anyway with one tap
                androidx.appcompat.app.AlertDialog.Builder(this@ChatActivity)
                    .setTitle("تحمل النموذج برضه؟")
                    .setMessage(
                        "الفحص بيقول إن الرام الفاضية أقل من المطلوب، بس ده تقدير متحفظ " +
                            "وممكن النموذج يشتغل عادي. لو حملته واتقفل التطبيق، النموذج " +
                            "هيتمنع تلقائيًا ومش هيضر حاجة. تحمله؟"
                    )
                    .setPositiveButton("حمله برضه") { _, _ ->
                        prefs.forceHeavyModel = true
                        // Remembered forever for this model - no repeat warning
                        modelManager.activeModel()?.let { prefs.setRamOverride(it.id, true) }
                        modelManager.anyDownloadedModel()?.let { prefs.setRamOverride(it.id, true) }
                        lastUserText?.let { handleUserText(it, isRetry = true, fromVoice = lastInputWasVoice) }
                    }
                    .setNegativeButton("لأ", null)
                    .show()
            } catch (e: Exception) {
                stopThinkingUi()
                adapter.removeLastIfTyping()
                addAiMessage(
                    "حصل خطأ في النموذج المحلي: ${e.message ?: e.javaClass.simpleName}\n" +
                        "جرب نموذج أصغر من تاب Models أو استخدم الـ cloud API."
                )
            } finally {
                InferenceGuardService.stop(this@ChatActivity)
            }
            persistHistory()
        }
    }

    /**
     * Cloud first, phone second. Every cloud failure is typed, so a 429, a bad
     * key or a dead network falls back to the on-device model instead of being
     * printed as if the assistant had answered.
     */
    private fun chatCloud(text: String, requested: ModelCatalog.LocalModel?) {
        // The offline safety net can be switched off entirely by the user
        val fallback = if (prefs.allowLocalFallback) requested else null
        lastUserText = text
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        val history = adapter.asTurns().dropLast(1)
        lifecycleScope.launch {
            startThinkingUi()
            val res = aiClient.chatDetailed(history, AlphaEngine.buildSystemPrompt(persona, prefs))
            stopThinkingUi()
            adapter.removeLastIfTyping()
            when (res) {
                is AiClient.Result.Ok -> {
                    val (rawSpoken, actions) = AlphaEngine.parseActions(res.text)
                    val spoken = AlphaEngine.sanitizeReply(rawSpoken, persona.displayName)
                    addAiMessageRevealed(
                        spoken.ifBlank { "اتنفذ ✅" },
                        source = "☁️ ${res.provider}"
                    )
                    speak(spoken)
                    buildFollowups(spoken)
                    if (actions.isNotEmpty()) confirmThenExecute(actions)
                    persistHistory()
                    scrollToBottom()
                }
                is AiClient.Result.NoKey -> {
                    addAiMessage(
                        "مفيش مفتاح ${res.provider} متسجل.\n" +
                            "اعمل واحد مجاني من: ${res.signupUrl}\n" +
                            "وبعدين الصقه في تاب More > المزوّد. المفتاح بيتشفر على الجهاز " +
                            "ومش بيتبعت لأي حد."
                    )
                    if (fallback != null) {
                        addAiMessage("هرد عليك من الجهاز دلوقتي 📱")
                        chatLocally(text, fallback)
                    }
                }
                is AiClient.Result.BadKey -> {
                    addAiMessage(
                        "${res.detail}\n" +
                            "الرد ده مش من الموديل - دي مشكلة في المفتاح. " +
                            "هرد عليك من الجهاز دلوقتي 📱"
                    )
                    if (fallback != null) chatLocally(text, fallback)
                }
                is AiClient.Result.RateLimited -> {
                    val wait = res.retryAfterSec?.let { " (استنى $it ثانية)" } ?: ""
                    addAiMessage(
                        "حد الطلبات المجانية على ${res.provider} خلص دلوقتي$wait. " +
                            "مش هيفضل كده - بيرجع بعد شوية أو بكرة."
                    )
                    if (fallback != null) {
                        addAiMessage("هرد عليك من الجهاز دلوقتي 📱")
                        chatLocally(text, fallback)
                    }
                }
                is AiClient.Result.Failed -> {
                    if (fallback != null) {
                        addAiMessage("السحابة مش راضية ترد (${res.detail}) - هرد من الجهاز 📱")
                        chatLocally(text, fallback)
                    } else {
                        addAiMessage(
                            "مش قادر أوصل للسحابة (${res.detail}) ومفيش موديل على الجهاز.\n" +
                                "اتأكد من النت، أو نزّل موديل من تاب Models."
                        )
                    }
                }
            }
            persistHistory()
        }
    }

    /**
     * Safety layer: phone actions with real-world consequences (calls,
     * WhatsApp, locking) never run silently - the user confirms first.
     */
    private fun confirmThenExecute(actions: List<AlphaEngine.Action>) {
        val risky = actions.filter { it.verb in AlphaEngine.DESTRUCTIVE_ACTIONS }
        val safe = actions - risky.toSet()
        if (safe.isNotEmpty()) {
            AlphaEngine.executeActions(this, safe).forEach { addAiMessage(it) }
        }
        if (risky.isEmpty()) return
        val description = risky.joinToString("، ") { a ->
            when (a.verb) {
                "call" -> "مكالمة ${a.arg}"
                "whatsapp" -> "فتح واتساب على ${a.arg}"
                "lock" -> "قفل الموبايل"
                else -> a.verb
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("تأكيد الأمر ⚠️")
            .setMessage("عايزني أنفذ: $description؟")
            .setPositiveButton("نفذ") { _, _ ->
                AlphaEngine.executeActions(this, risky).forEach { addAiMessage(it) }
            }
            .setNegativeButton("إلغاء") { _, _ ->
                addAiMessage("تمام، مكنش فيه تنفيذ ✋")
            }
            .show()
    }

    private fun regenerate() {
        val lastUser = adapter.snapshot().lastOrNull { it.isUser }?.text ?: return
        // Drop the last AI answer and answer again
        val snapshot = adapter.snapshot()
        val cut = snapshot.indexOfLast { it.isUser }
        adapter.restore(snapshot.subList(0, cut + 1))
        persistHistory()
        handleUserText(lastUser, isRetry = true)
    }

    private fun speak(text: String) {
        // Remember the answer even when it is not spoken: "كرر" reads this.
        if (text.isNotBlank()) prefs.lastSpokenText = text
        if (!prefs.ttsEnabled) return
        // Setting: typed questions can get silent answers
        if (!prefs.speakTypedReplies && !lastInputWasVoice) return
        VoiceManager.speak(
            this, text, persona,
            persona.voiceRate * prefs.voiceSpeed, persona.voicePitch
        )
    }

    private fun scrollToBottom(force: Boolean = false) {
        if (!prefs.autoScroll || adapter.itemCount == 0) return
        // Scroll lock: if he scrolled up to read something, don't yank him back
        if (!force && !isNearBottom()) return
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
    }

    /** True when the newest message is visible (or almost). */
    private fun isNearBottom(): Boolean {
        val lm = binding.chatRecycler.layoutManager as? LinearLayoutManager ?: return true
        val last = lm.findLastVisibleItemPosition()
        return last >= adapter.itemCount - 2
    }

    /** Search inside the current conversation and jump to the first hit. */
    private fun searchInChat() {
        val input = android.widget.EditText(this).apply {
            hint = if (isArabicUi()) "كلمة أو جزء من رسالة…" else "Word or part of a message…"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isArabicUi()) "بحث في المحادثة" else "Search this chat")
            .setView(input)
            .setPositiveButton(if (isArabicUi()) "ابحث" else "Search") { _, _ ->
                val query = input.text?.toString()?.trim().orEmpty()
                if (query.isEmpty()) return@setPositiveButton
                val hits = adapter.snapshot().withIndex()
                    .filter { it.value.text.contains(query, ignoreCase = true) }
                if (hits.isEmpty()) {
                    toast(if (isArabicUi()) "مفيش نتايج" else "No matches")
                } else {
                    toast(
                        if (isArabicUi()) "${hits.size} نتيجة - آخر واحدة تحت"
                        else "${hits.size} matches - latest one below"
                    )
                    binding.chatRecycler.smoothScrollToPosition(hits.last().index)
                }
            }
            .setNegativeButton(if (isArabicUi()) "لأ" else "Cancel", null)
            .show()
    }

    /** All starred messages across characters. */
    /** Swap the active on-device model (or go back to the cloud) in one tap. */
    private fun showModelSwitcher() {
        val ar = isArabicUi()
        val downloaded = ModelCatalog.MODELS.filter { modelManager.isDownloaded(it.id) }
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (downloaded.isEmpty()) {
            labels.add(if (ar) "مفيش موديل محمّل - افتح تاب Models" else "No model downloaded - open Models")
            actions.add {
                startActivity(Intent(this, ModelsActivity::class.java))
            }
        } else {
            downloaded.forEach { model ->
                val active = prefs.activeModelId == model.id
                labels.add(
                    (if (active) "✅ " else "") + model.displayName +
                        " · " + model.ramLabel + " · " + model.quant
                )
                actions.add {
                    prefs.activeModelId = model.id
                    refreshModelStatus()
                    toast(
                        if (ar) "بقى شغال على ${model.displayName}" else "Now using ${model.displayName}"
                    )
                }
            }
            labels.add(if (ar) "☁️ استخدم الـ Cloud API بدل المحلي" else "☁️ Use the cloud API instead")
            actions.add {
                prefs.preferLocal = false
                refreshModelStatus()
                toast(if (ar) "هيرد من الـ cloud" else "Replies come from the cloud")
            }
            labels.add(if (ar) "🏠 ارجع للمحلي" else "🏠 Back to on-device")
            actions.add {
                prefs.preferLocal = true
                refreshModelStatus()
                toast(if (ar) "هيرد من الموديل المحلي" else "Replies come from the device")
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (ar) "الموديل الشغال" else "Active model")
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .show()
    }

    /** Ready-made prompts - fills the input so he can tweak before sending. */
    private fun showQuickTemplates() {
        val ar = isArabicUi()
        val templates = arrayOf(
            if (ar) "لخصلي الكلام ده في 5 نقط:" else "Summarize this in 5 bullets:",
            if (ar) "ترجم الكلام ده للعربي:" else "Translate this to Arabic:",
            if (ar) "اشرحلي الموضوع ده ببساطة كأني مبتدئ:" else "Explain this simply, like I'm new to it:",
            if (ar) "اكتبلي ايميل رسمي قصير بخصوص:" else "Write a short formal email about:",
            if (ar) "راجع الكود ده وقولي فيه إيه غلط:" else "Review this code and tell me what's wrong:",
            if (ar) "اعملي خطة عملية من 5 خطوات لـ:" else "Give me a 5-step action plan for:",
            if (ar) "قارن بين الاتنين دول وقولي الأفضل ليه:" else "Compare these two and tell me which is better and why:",
            if (ar) "اكتبلي كابشن سوشيال ميديا جذاب عن:" else "Write a catchy social caption about:"
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (ar) "قوالب سريعة" else "Quick templates")
            .setItems(templates) { _, which ->
                binding.messageInput.setText(templates[which] + " ")
                binding.messageInput.setSelection(binding.messageInput.text?.length ?: 0)
                binding.messageInput.requestFocus()
            }
            .show()
    }

    /** Everything he can say offline, in one place. */
    private fun showVoiceCommandsHelp() {
        val lines = arrayOf(
            "📞 اتصال: \"اتصل بأحمد\" / \"كلم ماما\" / \"اقفل\"",
            "💬 واتساب: \"ابعت واتساب لأحمد\" / \"قول لأحمد إن…\"",
            "🎵 ميديا: \"شغل\" / \"وقف\" / \"التالي\" / \"اللي قبله\"",
            "🔊 الصوت: \"علي الصوت\" / \"وطي الصوت\" / \"اكتم\" / \"شغل الصوت\"",
            "💡 الشاشة: \"نور أكتر\" / \"نور أقل\" / \"الإعدادات\" / \"الواي فاي\"",
            "📶 اتصال: \"البلوتوث\" / \"الطيران\" / \"الهوت سبوت\"",
            "⏰ منبه: \"نبهني بعد 10 دقايق\" / \"الغي المنبه\"",
            "🧠 الذاكرة: \"افتكر إن…\" / \"إيه اللي فاكره عني\" / \"انسى…\"",
            "📱 نظام: \"افتح كذا\" / \"التطبيقات\" / \"اقفل التطبيق\"",
            "⚡ سريع: \"البطارية كام\" / \"النت شغال؟\" / \"المساحة\""
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isArabicUi()) "الأوامر الصوتية" else "Voice commands")
            .setMessage(lines.joinToString("\n\n"))
            .setPositiveButton("تمام") { _, _ -> }
            .show()
    }

    private fun showFavorites() {
        val favs = prefs.favorites()
        if (favs.isEmpty()) {
            toast(if (isArabicUi()) "مفيش رسايل مفضلة لسه - دوس مطولًا على أي رسالة" else "No starred messages yet - long-press any message")
            return
        }
        val text = favs.takeLast(30).reversed().joinToString("\n\n") { entry ->
            val parts = entry.split("|", limit = 3)
            if (parts.size == 3) "⭐ [${parts[0]}] ${parts[2].take(300)}" else "⭐ $entry"
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isArabicUi()) "المفضلة ⭐" else "Starred ⭐")
            .setMessage(text)
            .setPositiveButton("OK", null)
            .setNeutralButton(if (isArabicUi()) "امسح الكل" else "Clear all") { _, _ ->
                prefs.clearFavorites()
            }
            .show()
    }

    /** Writes the conversation to Downloads as a text file (no permission). */
    private fun exportChatToFile() {
        val transcript = buildString {
            append("Alpha AI - ").append(persona.displayName).append(" - ")
                .append(java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date())).append("\n\n")
            adapter.snapshot().forEach { msg ->
                append(if (msg.isUser) "Me: " else "${persona.displayName}: ")
                append(msg.text).append("\n\n")
            }
        }
        runCatching {
            val name = "AlphaAI-${persona.displayName}-" +
                java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                    .format(java.util.Date()) + ".txt"
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: error("no uri")
            contentResolver.openOutputStream(uri)?.use {
                it.write(transcript.toByteArray(Charsets.UTF_8))
            }
            toast(if (isArabicUi()) "اتصدرت في Downloads: $name" else "Exported to Downloads: $name")
        }.onFailure {
            toast(if (isArabicUi()) "التصدير فشل" else "Export failed")
        }
    }

    /**
     * Contextual follow-up chips under the latest AI reply: a question in the
     * reply gets yes/no options, other replies get deeper-dive shortcuts.
     */
    private fun buildFollowups(replyText: String) {
        binding.suggestionRow.removeAllViews()
        val ar = isArabicUi()
        val asks = replyText.contains('?') || replyText.contains('؟')
        val chips = if (asks) {
            if (ar) listOf("آه", "لأ", "قولي أكتر") else listOf("Yes", "No", "Tell me more")
        } else {
            if (ar) listOf("اشرح أكتر", "ومعلومة تانية؟", "لخصهالي")
            else listOf("Explain more", "Another fact?", "Summarize it")
        }
        binding.suggestionScroll.visibility = android.view.View.VISIBLE
        val density = resources.displayMetrics.density
        chips.forEach { chip ->
            val view = android.widget.TextView(this).apply {
                text = chip
                setTextColor(ContextCompat.getColor(this@ChatActivity, R.color.text_primary))
                textSize = 13f
                setBackgroundResource(R.drawable.bg_card_glass)
                val h = (14 * density).toInt()
                val v = (8 * density).toInt()
                setPadding(h, v, h, v)
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
                setOnClickListener {
                    binding.suggestionScroll.visibility = android.view.View.GONE
                    handleUserText(chip, isRetry = false, fromVoice = false)
                }
            }
            binding.suggestionRow.addView(view)
        }
    }

    /** Adds an AI reply with the typewriter reveal, then persists history. */
    private fun addAiMessageRevealed(text: String, source: String? = null) {
        adapter.addRevealed(ChatMessage(text, isUser = false, source = source))
        scrollToBottom()
        persistHistory() // full text is stored immediately - display only lags
    }

    private fun addAiMessage(
        text: String,
        typing: Boolean = false,
        speak: Boolean = false,
        source: String? = null
    ) {
        adapter.add(ChatMessage(text, isUser = false, isTyping = typing, source = source))
        scrollToBottom()
        if (!typing) persistHistory()
        if (speak) speak(text)
    }

    // ---------- history persistence ----------

    private fun persistHistory() {
        try {
            val arr = JSONArray()
            adapter.snapshot().takeLast(100).forEach { msg ->
                arr.put(
                    JSONObject().put("u", msg.isUser).put("t", msg.text)
                        .put("s", msg.source ?: "")
                )
            }
            prefs.saveChatHistory(persona.name, arr.toString())
        } catch (e: Exception) {
            // history is best-effort
        }
    }

    /** Put back whatever he typed but never sent. */
    private fun restoreDraft() {
        val draft = prefs.draft(persona.name)
        if (draft.isNotBlank() && binding.messageInput.text.isNullOrBlank()) {
            binding.messageInput.setText(draft)
            binding.messageInput.setSelection(draft.length)
        }
    }

    private fun restoreHistory() {
        try {
            val arr = JSONArray(prefs.chatHistory(persona.name))
            val items = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                items.add(
                    ChatMessage(
                        o.getString("t"), o.getBoolean("u"),
                        source = o.optString("s", "").ifBlank { null }
                    )
                )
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
        if (VoiceManager.listener === chatVoiceListener) {
            // Hand the speech listener back to background mode when it is on,
            // otherwise its mic stays closed until the watchdog fires.
            VoiceManager.listener = AssistantService.instance
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PERSONA = "extra_persona"
        const val EXTRA_START_VOICE = "extra_start_voice"
    }
}
