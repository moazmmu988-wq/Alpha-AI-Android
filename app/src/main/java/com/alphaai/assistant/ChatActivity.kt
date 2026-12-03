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

    // ---- voice: hands-free, wake word, pulse ----
    /** Keeps listening after every reply instead of one tap per question. */
    private var handsFree = false

    /** Silent turns in a row while listening, and when speech was last heard. */
    private var silentTurns = 0
    private var lastSpeechAt = 0L

    /** The newest partial transcript, so a turn without a final result is not lost. */
    private var lastPartial = ""
    private var lastPartialAt = 0L
    /** This pass is a passive wake-word pass, not a real question. */
    private var wakeMode = false
    private var wakeRestartAt = 0L
    /** Language the last utterance was actually spoken in. */
    private var lastLang = ""
    private var lastVoiceTranscript = ""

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

        persona = intent.getStringExtra(EXTRA_PERSONA)
            ?.let { name -> Persona.values().firstOrNull { it.name == name } }
            ?: Persona.KITTY

        binding.personaName.text = persona.displayName
        binding.personaAvatar.setImageResource(persona.avatarRes)
        refreshModelStatus()
        binding.personaStatus.setOnClickListener {
            startActivity(Intent(this, CloudSetupActivity::class.java))
        }
        binding.backButton.setOnClickListener { finish() }

        binding.chatRecycler.layoutManager =
            LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.chatRecycler.adapter = adapter

        VoiceManager.init(this)
        initSpeechRecognizer()
        updateTtsIcon()
        handsFree = prefs.handsFreeEnabled
        lastLang = prefs.voiceLanguage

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

        // A deliberate press, not a touch: too short is ignored, a drag is a
        // scroll, and a long hold is the hands-free switch.
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var downAt = 0L
        var downX = 0f
        var downY = 0f
        var dragged = false
        binding.micButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downAt = System.currentTimeMillis()
                    downX = event.rawX
                    downY = event.rawY
                    dragged = false
                    view.isPressed = true
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(event.rawX - downX) > slop ||
                        Math.abs(event.rawY - downY) > slop
                    ) {
                        dragged = true
                        view.isPressed = false
                    }
                    true
                }

                android.view.MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    val held = System.currentTimeMillis() - downAt
                    if (!dragged && held >= 900L) {
                        if (prefs.hapticsEnabled) {
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        }
                        toggleHandsFree()
                    } else if (!dragged && held >= 300L) {
                        if (prefs.hapticsEnabled) {
                            view.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                        }
                        onMicClicked()
                    }
                    true
                }

                android.view.MotionEvent.ACTION_CANCEL -> {
                    dragged = true
                    view.isPressed = false
                    true
                }

                else -> false
            }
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

        AppGridSheet.onOpen = {
            runOnUiThread { runCatching { AppGridSheet.show(this) } }
        }

        // Message gate: the card, and the only two decisions that exist
        binding.modeToggle.setOnClickListener { toggleInputMode() }
        binding.sendApproveButton.setOnClickListener { approveSend() }
        binding.sendCancelButton.setOnClickListener { cancelSend() }
        SendGate.onPending = { draft -> runOnUiThread { showSendGate(draft) } }
        SendGate.pending()?.let { showSendGate(it) }
        binding.regenerateButton.setOnClickListener { regenerate() }
        binding.chatMenuButton.setOnClickListener { showChatMenu() }

        // Tap the avatar to switch character without leaving the chat
        binding.personaAvatar.setOnClickListener { showPersonaPicker() }

        // Speaking indicator in the status line (only while this chat owns
        // the listener - background mode gets it back when the chat closes)
        chatVoiceListener = object : VoiceManager.Listener {
            override fun onSpeechStart() {
                val engine = VoiceManager.engineLabel()
                binding.personaStatus.text =
                    (if (isArabicUi()) "بتكلم… 🔊" else "Speaking… 🔊") +
                        if (engine.isNotBlank()) " ($engine)" else ""
                // Hands-free: keep the mic open while it talks, so talking over
                // it can interrupt (barge-in). Echo guard raises the threshold.
                if (handsFree && !VoiceService.running && !listening) {
                    binding.micButton.postDelayed({ if (handsFree && !VoiceService.running && !listening) startListening() }, 400)
                }
            }

            override fun onSpeechDone() {
                refreshModelStatus()
                if (handsFree && !VoiceService.running) {
                    binding.micButton.postDelayed({ if (handsFree && !VoiceService.running && !listening) startListening() }, 350)
                }
            }
        }
        VoiceManager.listener = chatVoiceListener

        if (prefs.keepScreenOn) {
            binding.root.keepScreenOn = true
        }

        restoreHistory()
        restoreDraft()

        if (adapter.itemCount == 0) {
            addAiMessage(greeting(), speak = false)
        }
        buildSuggestions()

        if (intent?.getBooleanExtra("hands_free", false) == true) {
            handsFree = true
            prefs.handsFreeEnabled = true
            VoiceService.start(this)
            toast(if (isArabicUi()) "تحت أمرك 👋" else "Listening 👋")
        }

        // Came from the voice history "send it again" button
        intent?.getStringExtra("utterance")?.let { said ->
            if (said.isNotBlank()) {
                binding.messageInput.post { handleUserText(said, isRetry = false, fromVoice = true) }
            }
        }

        if (intent.getBooleanExtra(EXTRA_START_VOICE, false)) {
            binding.messageInput.postDelayed({ onMicClicked() }, 800)
        }
    }

    override fun onResume() {
        super.onResume()
        AppForeground.enter()
        refreshModelStatus()
        refreshAccessibilityBanner()
        refreshBubble()
        applyInputMode()
        // Entering the chat never starts recording: the mic only opens on a
        // deliberate press, or when the background service already runs.
        handsFree = prefs.handsFreeEnabled
        // Whatever the background service hears lands here while the chat is open
        VoiceBus.onUtterance = { text -> runOnUiThread { onServiceUtterance(text) } }
        VoiceBus.onPartial = { text ->
            runOnUiThread {
                if (prefs.showPartials && text.isNotBlank()) {
                    binding.messageInput.setText(text)
                    binding.messageInput.setSelection(text.length)
                }
            }
        }
        VoiceBus.onLevel = { level -> runOnUiThread { updatePulse(level) } }
        VoiceBus.onError = { line -> runOnUiThread { toast(line) } }
        VoiceBus.pendingUtterance?.let { pending ->
            VoiceBus.pendingUtterance = null
            onServiceUtterance(pending)
        }
    }

    /**
     * Phone control is checked on every resume, not once at setup: a hard
     * crash makes Android switch the accessibility service off, so the app
     * has to notice and say it instead of failing every action in silence.
     */
    private fun refreshAccessibilityBanner() {
        runCatching {
            val declared = AccessibilityController.isDeclared(this)
            val on = declared && AccessibilityController.canAct(this)
            binding.accessibilityBanner.visibility =
                if (on) android.view.View.GONE else android.view.View.VISIBLE
            binding.accessibilityBannerButton.visibility =
                if (declared) android.view.View.VISIBLE else android.view.View.GONE
            binding.accessibilityBannerText.text = if (!declared) {
                AccessibilityController.MISSING_LINE_AR
            } else {
                AccessibilityController.OFF_LINE_AR +
                    "\nلو التطبيق كان عمل كراش، أندرويد بيفصل الخدمة لوحده - فعّلها تاني من هنا."
            }
            binding.accessibilityBannerButton.setOnClickListener {
                AccessibilityController.openSettings(this)
            }
        }
    }

    /**
     * Voice mode or text mode, chosen once instead of pressed every turn.
     *
     * Voice mode opens the mic by itself and re-arms after every reply; text
     * mode leaves the mic closed and waits for the keyboard. The label is the
     * only thing he has to look at to know which one is on.
     */
    private fun applyInputMode() {
        runCatching {
            val voice = prefs.inputMode == "voice"
            binding.modeToggle.text = if (voice) "🎙 صوتي" else "⌨️ كتابي"
            if (voice) {
                if (!listening && !VoiceManager.isSpeaking()) {
                    binding.micButton.postDelayed({
                        if (prefs.inputMode == "voice" && !listening) startListening()
                    }, 400)
                }
            } else {
                handsFree = false
                continuousDictation = false
                if (listening) stopListeningUi()
            }
        }
    }

    private fun toggleInputMode() {
        prefs.inputMode = if (prefs.inputMode == "voice") "text" else "voice"
        applyInputMode()
        toast(
            if (prefs.inputMode == "voice") "وضع صوتي: بيتسمع لوحده"
            else "وضع كتابي: مستني الكيبورد"
        )
    }

    /**
     * The bubble, made discoverable instead of documented.
     *
     * Without the "display over other apps" permission nothing can appear, so
     * the chat says what the bubble is and offers the one button that grants
     * it. Once granted, the bubble starts on its own: the switch in settings
     * is there to turn it off, not the only way to turn it on.
     */
    private fun refreshBubble() {
        runCatching {
            val granted = BubbleService.canOverlay(this)
            if (granted && prefs.bubbleEnabled && !BubbleService.running) {
                val started = BubbleService.ensureStarted(this)
                if (!started) {
                    toast("الإذن موجود بس الأيقونة مش عايزة تظهر، جرب تقفل التطبيق وتفتحه تاني")
                }
            }
            val show = !granted && !prefs.bubbleCardSeen
            binding.bubbleBanner.visibility =
                if (show) android.view.View.VISIBLE else android.view.View.GONE
            binding.bubbleBannerButton.setOnClickListener {
                prefs.bubbleCardSeen = true
                binding.bubbleBanner.visibility = android.view.View.GONE
                runCatching { startActivity(BubbleService.overlaySettingsIntent(this)) }
            }
        }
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
            if (ar) "الموديل السحابي ☁️" else "Cloud model ☁️",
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
                    11 -> startActivity(Intent(this, CloudSetupActivity::class.java))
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
        val provider = CloudProviders.byId(prefs.cloudProvider)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("⚡ Alpha Engine")
            .setMessage(
                buildString {
                    append("Provider: ").append(provider.label).append("\n")
                    append("Model: ").append(prefs.effectiveCloudModel()).append("\n")
                    append("Replies generated: ").append(replies).append("\n")
                    if (avg > 0f) {
                        append("Average speed: ")
                            .append(String.format(java.util.Locale.US, "%.1f", avg))
                            .append(" tok/s\n")
                    }
                    append("Reply length: ").append(prefs.replyLength)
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


    // ---------- model download (via background service) ----------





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
                    VoiceSession.listening = true
                    updatePulse(0f)
                }

                override fun onResults(results: Bundle?) {
                    val matches = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull()?.trim().orEmpty()
                    VoiceSession.stopSilenceWatch()
                    val scores = results?.getFloatArray(RecognizerIntent.EXTRA_CONFIDENCE_SCORES)
                    if (wakeMode) {
                        if (checkWakePhrase(text, scores)) {
                            wakeMode = false
                            enterHandsFree(fromWake = true)
                        } else {
                            restartWakeListening()
                        }
                        return
                    }
                    if (text.isNotBlank()) {
                        silentTurns = 0
                        lastSpeechAt = System.currentTimeMillis()
                        lastVoiceTranscript = text
                        lastLang = VoiceSession.languageFor(text, prefs.voiceLanguage)
                    }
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
                        // A spoken "yes" only exists while the send card is open.
                        if (!handleSpokenConfirmation(text)) {
                            handleUserText(text, isRetry = false, fromVoice = true)
                        }
                    }
                }

                override fun onError(error: Int) {
                    VoiceSession.stopSilenceWatch()
                    // No final result, but there was speech a moment ago: use
                    // the last stable partial instead of asking him to repeat.
                    if ((error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) &&
                        lastPartial.isNotBlank() &&
                        System.currentTimeMillis() - lastPartialAt < 5_000L
                    ) {
                        val recovered = lastPartial.trim()
                        lastPartial = ""
                        stopListeningUi()
                        binding.messageInput.setText("")
                        handleUserText(recovered, isRetry = false, fromVoice = true)
                        return
                    }
                    val silent = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    if (wakeMode) {
                        // A wake pass that heard nothing is normal, not an error
                        stopListeningUi()
                        restartWakeListening()
                        return
                    }
                    if (silent && (continuousDictation || handsFree)) {
                        // A silent turn stays silent: nothing is written into the
                        // chat. The retry backs off instead of spinning at full
                        // rate, and a long idle stretch ends the mode with one
                        // short line rather than listening to an empty room.
                        silentTurns++
                        val idleMs = System.currentTimeMillis() - lastSpeechAt
                        if (silentTurns > 14 || (lastSpeechAt > 0L && idleMs > 120_000L)) {
                            stopListeningUi()
                            handsFree = false
                            continuousDictation = false
                            toast(
                                if (isArabicUi()) "قفلت الاستماع عشان مفيش كلام. دوس الميك لما تحتاجني."
                                else "I stopped listening because it was quiet. Tap the mic when you need me."
                            )
                        } else {
                            val wait = minOf(400L * (1L shl minOf(silentTurns, 4)), 8_000L)
                            binding.micButton.postDelayed({ if (!listening) startListening() }, wait)
                        }
                        return
                    }
                    stopListeningUi()
                    if (silent) {
                        // Keep whatever the partial pass already produced, so a
                        // failed transcription is one tap away from a retry.
                        val partial = binding.messageInput.text?.toString().orEmpty()
                        toast(
                            if (partial.isNotBlank()) {
                                if (isArabicUi()) "مسمعتش آخر جزء. الكلام اللي ظهر سايبه في الخانة."
                                else "I missed the end. The text I heard is still in the box."
                            } else {
                                if (isArabicUi()) "مسمعتش حاجة، دوس الميك وجرب تاني" else "I didn't catch that, tap the mic again"
                            }
                        )
                    } else {
                        toast(if (isArabicUi()) "التعرف الصوتي وقع. جرّب تاني." else "Speech recognition failed. Try again.")
                    }
                    if (handsFree) {
                        binding.micButton.postDelayed({ if (handsFree && !listening) startListening() }, 900)
                    }
                }

                override fun onEndOfSpeech() {
                    VoiceSession.stopSilenceWatch()
                    stopListeningUi()
                }

                override fun onBeginningOfSpeech() {
                    VoiceSession.onSpeechActivity(prefs.voiceSilenceMs) { endUtterance() }
                    VoiceSession.tick(this@ChatActivity, 16)
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val level = VoiceSession.levelFromRms(rmsdB)
                    VoiceSession.level = level
                    updatePulse(level)
                    if (level >= VoiceSession.SPEECH_LEVEL) {
                        // Voice activity, not a fixed timer: the silence
                        // watchdog restarts on every sign of speech.
                        VoiceSession.onSpeechActivity(prefs.voiceSilenceMs) { endUtterance() }
                    }
                    // Barge-in: a clearly louder voice stops the reply at once.
                    if (VoiceManager.isSpeaking() && level >= VoiceSession.BARGE_IN_LEVEL) {
                        VoiceManager.stop()
                        VoiceSession.tick(this@ChatActivity, 20)
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: Bundle?) {
                    // The recognizer repeats the same partial many times a
                    // second. Identical text is dropped, and the newest text is
                    // remembered so a turn that ends without a final result can
                    // still be used instead of losing what he said.
                    val live = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (live != null && live != lastPartial) {
                        lastPartial = live
                        lastPartialAt = System.currentTimeMillis()
                    }
                    if (!prefs.showPartials) return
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

    private var lastMicPressAt = 0L

    private fun onMicClicked() {
        // Two presses a fraction apart are one intention, not two
        val now = System.currentTimeMillis()
        if (now - lastMicPressAt < 800L) return
        lastMicPressAt = now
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

    private fun startListening(wake: Boolean = false) {
        val recognizer = speechRecognizer ?: run {
            toast(if (isArabicUi()) "التعرف الصوتي مش متاح على الجهاز ده" else "Speech recognition is not available on this device")
            return
        }
        if (!MicOwner.acquire("chat")) {
            toast(if (isArabicUi()) "المايك مشغول في مكان تاني دلوقتي" else "The mic is busy right now")
            return
        }
        wakeMode = wake
        val lang = if (prefs.autoLanguage && lastLang.isNotBlank()) lastLang else prefs.voiceLanguage
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // On-device recognition first: a wake pass must not cost a network
            // round trip, and the phone should hear its own name offline.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            if (prefs.autoLanguage) {
                putExtra(
                    RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES,
                    arrayListOf("ar-EG", "en-US")
                )
            }
        }
        listening = true
        VoiceSession.listening = true
        runCatching { recognizer.startListening(intent) }
        binding.micButton.alpha = 1.0f
        binding.messageInput.hint = getString(R.string.listening)
        VoiceSession.focusForListening(this, prefs.duckOthers)
        // Waiting for speech to start gets a longer window than silence in the
        // middle of a sentence; both restart on every sign of voice activity.
        VoiceSession.onSpeechActivity(prefs.voiceSilenceMs + 2500) { endUtterance() }
        if (!wake) VoiceSession.tick(this, 14)
        updatePulse(0f)
    }

    /** The silence watchdog fired: let the recognizer finish this pass. */
    private fun endUtterance() {
        if (!listening) return
        VoiceSession.stopSilenceWatch()
        runCatching { speechRecognizer?.stopListening() }
    }

    private fun stopListeningUi() {
        listening = false
        wakeMode = false
        MicOwner.release("chat")
        VoiceSession.listening = false
        VoiceSession.stopSilenceWatch()
        VoiceSession.abandonFocus(this)
        binding.micButton.alpha = 0.85f
        binding.messageInput.hint = getString(R.string.type_message)
        updatePulse(0f)
    }

    /** The pulse: real input amplitude, never a looping decoration. */
    private fun updatePulse(level: Float) {
        val view = binding.micPulse
        if (!VoiceSession.listening) {
            view.visibility = android.view.View.GONE
            view.alpha = 0f
            return
        }
        view.visibility = android.view.View.VISIBLE
        val scale = 1f + level * 0.55f
        view.scaleX = scale
        view.scaleY = scale
        view.alpha = 0.15f + level * 0.6f
    }

    private fun toggleHandsFree() {
        handsFree = !handsFree
        prefs.handsFreeEnabled = handsFree
        VoiceSession.tick(this, 22)
        // The mic belongs to the foreground service in this mode: that is the
        // only way Android keeps it alive with the screen off.
        runCatching { speechRecognizer?.stopListening() }
        stopListeningUi()
        if (handsFree) {
            VoiceService.start(this)
            toast(
                if (isArabicUi()) "الاستماع المتواصل شغال، وحتى لو الشاشة قفلت. اقفله من الإشعار أو بالضغط المطول تاني."
                else "Hands-free is on, even with the screen off. Stop it from the notification or by long-pressing the mic."
            )
        } else {
            VoiceService.stop(this)
            toast(if (isArabicUi()) "الاستماع المتواصل اتقفل." else "Hands-free off.")
        }
    }

    /** An utterance the background service heard. */
    private fun onServiceUtterance(text: String) {
        if (text.isBlank()) {
            binding.messageInput.setText("")
            return
        }
        updatePulse(0f)
        handleUserText(text, isRetry = false, fromVoice = true)
    }

    private fun enterHandsFree(fromWake: Boolean) {
        handsFree = true
        prefs.handsFreeEnabled = true
        VoiceSession.tick(this, 26)
        if (fromWake) {
            toast(if (isArabicUi()) "تحت أمرك 👋" else "Listening 👋")
            VoiceManager.speak(this, "تحت أمرك", persona, 1.0f, 1.0f)
        }
        startListening()
    }

    /** True when the utterance opens with the wake phrase (يا ألفا and friends). */
    private fun checkWakePhrase(text: String, scores: FloatArray? = null): Boolean {
        if (text.isBlank()) return false
        if (!WakeWord.heard(text)) return false
        return WakeWord.confident(scores)
    }

    private fun restartWakeListening() {
        if (!prefs.wakeWordEnabled || handsFree) return
        val now = System.currentTimeMillis()
        if (now - wakeRestartAt < 800) return
        wakeRestartAt = now
        binding.micButton.postDelayed({
            if (prefs.wakeWordEnabled && !handsFree && !listening) startListening(wake = true)
        }, 600)
    }

    /** True when he asked to see the apps rather than for a spoken answer. */
    private fun wantsAppGrid(text: String): Boolean {
        val said = normalizeAr(text)
        val phrases = listOf(
            "افتح التطبيقات", "افتحلي التطبيقات", "قائمه التطبيقات", "كل التطبيقات",
            "شبكه التطبيقات", "open apps", "app list", "show apps"
        )
        return phrases.any { said.contains(normalizeAr(it)) }
    }

    private fun normalizeAr(input: String): String = input
        .replace(Regex("[\\u064B-\\u065F\\u0670\\u0640]"), "")
        .replace('أ', 'ا')
        .replace('إ', 'ا')
        .replace('آ', 'ا')
        .replace('ة', 'ه')
        .replace('ى', 'ي')
        .replace(Regex("\\s+"), " ")
        .trim()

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
        // "افتح التطبيقات" opens the grid, not a text list of package names
        if (wantsAppGrid(text)) {
            if (!isRetry) {
                adapter.add(ChatMessage(text, isUser = true))
                persistHistory()
                scrollToBottom()
            }
            AppGridSheet.show(this)
            addAiMessage("دي التطبيقات كلها. دوس على اللي عايزه.", speak = false)
            return
        }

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

        localOnlyNext = false
        chatCloud(text)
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


    /**
     * Cloud first, phone second. Every cloud failure is typed, so a 429, a bad
     * key or a dead network falls back to the on-device model instead of being
     * printed as if the assistant had answered.
     */
    private fun chatCloud(text: String) {
        lastUserText = text
        AppLog.add("chat", "send ${text.length} chars")
        addAiMessage("", typing = true)
        binding.chatRecycler.smoothScrollToPosition(adapter.itemCount - 1)
        // asTurns() already drops the typing placeholder and blank text, so
        // the last turn here IS the message he just sent. dropLast(1) used to
        // remove it, which sent a conversation that ended on the assistant's
        // turn - the provider rejects that, and it rejected every later send
        // the same way.
        val history = adapter.asTurns()
        lifecycleScope.launch {
            startThinkingUi()
            // Function calling: the model asks for phone actions, the app runs
            // them through the same command layer a typed sentence uses.
            val risky = mutableListOf<AlphaEngine.Action>()
            val res = aiClient.chatWithTools(
                history,
                AlphaEngine.buildToolPrompt(persona, prefs, text),
                ToolRegistry.schema()
            ) { calls ->
                val confirmFirst = calls.filter { ToolRegistry.isDestructive(it.name) }
                confirmFirst.forEach { call ->
                    ToolRegistry.toAction(call.name, call.args)?.let { risky.add(it) }
                }
                calls.filterNot { ToolRegistry.isDestructive(it.name) }
                    .map { ToolRegistry.run(this@ChatActivity, it.name, it.args) } +
                    confirmFirst.map { "⏳ ${it.name} مستني تأكيدك" }
            }
            stopThinkingUi()
            adapter.removeLastIfTyping()
            when (res) {
                is AiClient.Result.Ok -> {
                    // One bubble for all the action results. One bubble per
                    // result used to leave two assistant turns in a row, and
                    // that is what the provider rejected on every later send.
                    if (res.outcomes.isNotEmpty()) {
                        addAiMessage(res.outcomes.joinToString("\n"))
                    }
                    val (rawSpoken, actions) = AlphaEngine.parseActions(res.text)
                    val spoken = AlphaEngine.sanitizeReply(rawSpoken, persona.displayName)
                    addAiMessageRevealed(
                        spoken.ifBlank { "اتنفذ ✅" },
                        source = "☁️ ${res.provider}"
                    )
                    speak(spoken)
                    if (lastInputWasVoice) {
                        VoiceSession.record(this@ChatActivity, lastUserText.orEmpty(), spoken)
                    }
                    buildFollowups(spoken)
                    if (risky.isNotEmpty()) confirmThenExecute(risky)
                    if (actions.isNotEmpty()) confirmThenExecute(actions)
                    persistHistory()
                    scrollToBottom()
                    if (prefs.inputMode == "voice" && !listening) {
                        binding.micButton.postDelayed({
                            if (prefs.inputMode == "voice" && !listening && !VoiceManager.isSpeaking()) {
                                startListening()
                            }
                        }, 700)
                    }
                }
                is AiClient.Result.NoKey -> {
                    addAiMessage(
                        "مفيش مفتاح ${res.provider} متسجل.\n" +
                            "اعمل واحد مجاني من: ${res.signupUrl}\n" +
                            "وبعدين الصقه في تاب More > المزوّد. المفتاح بيتشفر على الجهاز " +
                            "ومش بيتبعت لأي حد."
                    )
                    needsConnection()
                }
                is AiClient.Result.BadKey -> {
                    addAiMessage(
                        "${res.detail}\n" +
                            "دي مشكلة في المفتاح نفسه - افتح تاب More > المزوّد " +
                            "والصق مفتاح صحيح من Google AI Studio."
                    )
                }
                is AiClient.Result.RateLimited -> {
                    val wait = res.retryAfterSec?.let { " (استنى $it ثانية)" } ?: ""
                    addAiMessage(
                        "الحصة خلصت النهاردة ⏳$wait\n" +
                            "المفتاح شغال، بس الحد المجاني لـ ${res.provider} خلص. " +
                            "لو حد تاني في العيلة بيستخدم نفس المفتاح، انتو الاتنين " +
                            "بتشاركوا في نفس الحصة.\n" +
                            "هيرجع لوحده بعد شوية أو بكرة الصبح."
                    )
                }
                is AiClient.Result.Failed -> {
                    AppLog.add("chat", "failed kind=${res.kind}")
                    addAiMessage(aiClient.failureLine(res))
                }
            }
            persistHistory()
        }
    }

    /**
     * Safety layer: phone actions with real-world consequences (calls,
     * WhatsApp, locking) never run silently - the user confirms first.
     */
    /** Status line: which brain is answering right now. */
    private fun refreshModelStatus() {
        val provider = CloudProviders.byId(prefs.cloudProvider)
        binding.personaStatus.text = when {
            prefs.apiKey.isBlank() -> "مفيش مفتاح - افتح تاب More"
            prefs.chatLocalOnly -> "وضع الخصوصية: السحابة مقفولة"
            else -> "☁️ ${provider.label} · ${prefs.effectiveCloudModel()}"
        }
        binding.personaStatus.setTextColor(
            ContextCompat.getColor(this, R.color.text_secondary)
        )
    }

    /** Cloud-only: the honest answer when there is no connection. */
    private fun needsConnection() {
        addAiMessage(
            "محتاج نت عشان أرد 🌐\n" +
                "شغّل البيانات أو الواي فاي وجرب تاني - التطبيق بيعتمد على السحابة دلوقتي."
        )
    }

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

    // ---------- message gate: nothing leaves without this ----------

    private fun showSendGate(draft: SendGate.Draft) {
        binding.sendGateText.text = buildString {
            append("هبعت لـ \"").append(draft.chat).append("\" على ")
            append(draft.app).append(":\n")
            append("\"").append(draft.text).append("\"")
        }
        binding.sendGateBar.visibility = android.view.View.VISIBLE
        SendGate.markShown()
    }

    /**
     * A spoken "أبعتها" while the card is open.
     *
     * Only a closed set of clear confirmations counts, only inside twenty
     * seconds of the card appearing, and only once: the same single-use flag
     * the button uses. "ماشي" and "خلاص" are not a yes - they get one more
     * question instead, because a send cannot be taken back.
     */
    private fun handleSpokenConfirmation(text: String): Boolean {
        if (SendGate.pending() == null) return false
        if (!SendGate.isOpen(20_000L)) return false
        val said = text.trim().trimEnd('؟', '!', '.', '،')
        val confirms = listOf(
            "أبعتها", "ابعتها", "ابعت", "ابعتيه", "أيوه ابعت", "ايوه ابعت", "تمام ابعت"
        )
        if (confirms.any { said == it || said.endsWith(" $it") }) {
            AppLog.add("send", "confirmed by voice")
            approveSend(source = "voice")
            return true
        }
        val ambiguous = listOf("ماشي", "خلاص", "أيوه", "ايوه", "تمام", "ok")
        if (ambiguous.any { said == it }) {
            val line = "أبعتها فعلاً؟ قول \"أبعتها\" أو دوس الزرار."
            addAiMessage(line)
            speak("أبعتها فعلاً؟")
            return true
        }
        return false
    }

    /** The only place in the app that sends a message the assistant wrote. */
    private fun approveSend(source: String = "button") {
        val draft = SendGate.pending()
        binding.sendGateBar.visibility = android.view.View.GONE
        if (draft == null) return
        SendGate.allowSendTap()
        AppLog.add("send", "approved by $source")
        val line = ComposeFlow.sendNow(this, draft)
        SendGate.clear()
        addAiMessage(line)
        speak(line)
    }

    private fun cancelSend() {
        val draft = SendGate.clear()
        binding.sendGateBar.visibility = android.view.View.GONE
        if (draft != null) {
            // Clear what was typed, so "لأ" leaves nothing half-written
            runCatching { ScreenReader.typeInto("", null, true) }
        }
        val line = if (draft == null) "مفيش رسالة معلقة." else "مسحت المسودة، ومبعتش حاجة."
        addAiMessage(line)
        speak(line)
    }

    private fun speak(text: String) {
        // Remember the answer even when it is not spoken: "كرر" reads this.
        if (text.isNotBlank()) prefs.lastSpokenText = text
        if (!prefs.ttsEnabled) return
        // Setting: typed questions can get silent answers
        if (!prefs.speakTypedReplies && !lastInputWasVoice) return
        VoiceSession.focusForSpeech(this)
        if (prefs.voiceBluetooth) VoiceSession.routeToBluetooth(this, true)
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


    private fun isArabicUi(): Boolean = prefs.voiceLanguage.startsWith("ar")

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    override fun onPause() {
        AppForeground.leave()
        VoiceBus.onUtterance = null
        VoiceBus.onPartial = null
        VoiceBus.onLevel = null
        VoiceBus.onError = null
        super.onPause()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.getStringExtra("utterance")?.let { said ->
            if (said.isNotBlank()) handleUserText(said, isRetry = false, fromVoice = true)
        }
    }

    override fun onDestroy() {
        MicOwner.release("chat")
        SendGate.onPending = null
        AppGridSheet.onOpen = null
        VoiceSession.stopSilenceWatch()
        VoiceSession.abandonFocus(this)
        if (prefs.voiceBluetooth) VoiceSession.routeToBluetooth(this, false)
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
