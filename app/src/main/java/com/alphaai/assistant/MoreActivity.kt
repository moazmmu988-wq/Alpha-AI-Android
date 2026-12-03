package com.alphaai.assistant

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings

import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityMoreBinding
import java.util.Locale

class MoreActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMoreBinding
    private lateinit var prefs: Prefs
    private lateinit var modelManager: ModelManager
    private val aiClient by lazy { AiClient(prefs) }

    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshAssistantStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The API key lives on this screen: block screenshots and screen
        // recording so the field cannot be captured by another app.
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_SECURE,
            android.view.WindowManager.LayoutParams.FLAG_SECURE
        )
        binding = ActivityMoreBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        modelManager = ModelManager(this, prefs)

        binding.backButton.setOnClickListener { finish() }

        setupLocalAi()
        setupApi()
        setupCloud()
        setupAssistant()
        setupVoice()
        setupBackground()
        setupStorage()
        setupLanguage()
        setupPhoneControl()
        setupExtraPrompt()
        setupV5()
        refreshHdVoiceStatus()

        binding.aboutText.text =
            "Alpha AI v${appVersion()}\nYour intelligent companion - on-device and cloud AI.\n" +
                "Kitty · Stacy · Alpha · Nexus\n" +
                "On-device engine: llama.cpp · Neural voice: sherpa-onnx (Piper)\n" +
                "Models from Hugging Face (Qwen2.5 family).\n" +
                "github.com/moazmmu988-wq/Alpha-AI-Android"
        binding.aboutText.setOnClickListener {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://github.com/moazmmu988-wq/Alpha-AI-Android")
                )
            )
        }
    }

    // ---------- On-device AI ----------

    private fun setupLocalAi() {
        binding.preferLocalSwitch.isChecked = prefs.preferLocal
        binding.preferLocalSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.preferLocal = checked
        }

        fun maxTokensLabel(v: Int) = "Max reply tokens: $v"
        fun contextLabel(v: Int) = "Context size: $v tokens"
        fun threadsLabel(v: Int) = "CPU threads: $v"
        fun tempLabel(v: Float) = "Creativity (temperature): %.2f".format(Locale.US, v)

        // maxTokens: 32..2048 step 32
        binding.seekMaxTokens.progress = ((prefs.genMaxTokens - 32) / 32).coerceIn(0, 63)
        binding.maxTokensValue.text = maxTokensLabel(prefs.genMaxTokens)
        binding.seekMaxTokens.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p * 32 + 32
            prefs.genMaxTokens = v
            binding.maxTokensValue.text = maxTokensLabel(v)
        })

        // context: 512..8192 step 512
        binding.seekContext.progress = (prefs.genContextSize / 512 - 1).coerceIn(0, 15)
        binding.contextValue.text = contextLabel(prefs.genContextSize)
        binding.seekContext.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = (p + 1) * 512
            prefs.genContextSize = v
            binding.contextValue.text = contextLabel(v)
        })

        // threads: 1..8
        binding.seekThreads.progress = (prefs.genThreads - 1).coerceIn(0, 7)
        binding.threadsValue.text = threadsLabel(prefs.genThreads)
        binding.seekThreads.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p + 1
            prefs.genThreads = v
            binding.threadsValue.text = threadsLabel(v)
        })

        // temperature: 0..2.0 (progress / 100)
        binding.seekTemp.progress = (prefs.genTemperature * 100).toInt().coerceIn(0, 200)
        binding.tempValue.text = tempLabel(prefs.genTemperature)
        binding.seekTemp.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p / 100f
            prefs.genTemperature = v
            binding.tempValue.text = tempLabel(v)
        })

        // top-p: 0.05..1.0
        binding.seekTopP.progress = ((prefs.genTopP - 0.05f) * 100).toInt().coerceIn(0, 95)
        binding.topPValue.text = "Top-p: %.2f".format(Locale.US, prefs.genTopP)
        binding.seekTopP.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p / 100f + 0.05f
            prefs.genTopP = v
            binding.topPValue.text = "Top-p: %.2f".format(Locale.US, v)
        })

        // top-k: 0..200 (0 = disabled)
        binding.seekTopK.progress = prefs.genTopK.coerceIn(0, 200)
        binding.topKValue.text = "Top-k: ${prefs.genTopK}"
        binding.seekTopK.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.genTopK = p
            binding.topKValue.text = "Top-k: $p"
        })

        // seed: 0 = random, else 1..999
        binding.seekSeed.progress = if (prefs.genSeed < 0) 0 else prefs.genSeed.coerceIn(1, 999)
        binding.seedValue.text =
            if (prefs.genSeed < 0) "Seed: random" else "Seed: ${prefs.genSeed}"
        binding.seekSeed.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.genSeed = if (p == 0) -1 else p
            binding.seedValue.text = if (p == 0) "Seed: random" else "Seed: $p"
        })

        binding.wifiOnlySwitch.isChecked = prefs.wifiOnlyDownloads
        binding.wifiOnlySwitch.setOnCheckedChangeListener { _, checked ->
            prefs.wifiOnlyDownloads = checked
        }
        binding.keepScreenSwitch.isChecked = prefs.keepScreenOn
        binding.keepScreenSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.keepScreenOn = checked
        }
    }

    // ---------- App language ----------

    private fun setupLanguage() {
        refreshLanguageButtons()
        binding.langSystemButton.setOnClickListener { setAppLanguage("system") }
        binding.langArButton.setOnClickListener { setAppLanguage("ar") }
        binding.langEnButton.setOnClickListener { setAppLanguage("en") }
    }

    private fun setAppLanguage(lang: String) {
        if (prefs.appLanguage == lang) return
        prefs.appLanguage = lang
        if (lang == "ar") prefs.voiceLanguage = "ar-EG"
        if (lang == "en") prefs.voiceLanguage = "en-US"
        val tags = if (lang == "system") "" else lang
        androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
            androidx.core.os.LocaleListCompat.forLanguageTags(tags)
        )
    }

    private fun refreshLanguageButtons() {
        val current = prefs.appLanguage
        binding.langSystemButton.alpha = if (current == "system") 1.0f else 0.6f
        binding.langArButton.alpha = if (current == "ar") 1.0f else 0.6f
        binding.langEnButton.alpha = if (current == "en") 1.0f else 0.6f
    }

    // ---------- Phone control (accessibility) ----------

    private fun setupPhoneControl() {
        refreshAccessibilityStatus()
        binding.enableAccessibilityButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun refreshAccessibilityStatus() {
        val enabled = AccessibilityController.isEnabled(this)
        val bound = AccessibilityController.isBound()
        binding.accessibilityStatus.text = when {
            bound -> getString(R.string.phone_control_enabled)
            enabled -> "الخدمة مفعّلة في إعدادات الجهاز بس لسه مش متصلة. " +
                "اقفل التطبيق وافتحه تاني (أو اقفل التفعيل وشغّله تاني)."
            else -> getString(R.string.phone_control_explain)
        }
        binding.enableAccessibilityButton.isEnabled = !enabled
        binding.enableAccessibilityButton.alpha = if (enabled) 0.5f else 1.0f
    }

    // ---------- Character boost prompt ----------

    private var extraPromptPersona: Persona = Persona.KITTY

    private fun setupExtraPrompt() {
        binding.extraPersonaStacy.setOnClickListener { selectExtraPersona(Persona.STACY) }
        binding.extraPersonaAlpha.setOnClickListener { selectExtraPersona(Persona.ALPHA) }
        binding.extraPersonaNexus.setOnClickListener { selectExtraPersona(Persona.NEXUS) }
        binding.extraPersonaKitty.setOnClickListener { selectExtraPersona(Persona.KITTY) }
        selectExtraPersona(Persona.KITTY)
        binding.saveExtraPromptButton.setOnClickListener {
            val text = binding.extraPromptInput.text?.toString().orEmpty()
            if (binding.overridePromptSwitch.isChecked) {
                // Advanced: the text fully replaces the built-in persona
                prefs.setPromptOverride(extraPromptPersona.name, text)
            } else {
                prefs.setPromptOverride(extraPromptPersona.name, "")
                prefs.setExtraPrompt(extraPromptPersona.name, text)
            }
            Toast.makeText(this, getString(R.string.saved), Toast.LENGTH_SHORT).show()
        }
        binding.overridePromptSwitch.setOnCheckedChangeListener { _, checked ->
            // Reload the right text for the new mode so nothing is lost
            val override = prefs.promptOverride(extraPromptPersona.name)
            binding.extraPromptInput.setText(
                if (checked) override.ifBlank { extraPromptPersona.systemPrompt }
                else prefs.extraPrompt(extraPromptPersona.name)
            )
        }
        binding.seekPersonaPitch.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.setPersonaPitchFactor(extraPromptPersona.name, 0.5f + p / 100f)
        })
        binding.seekPersonaRate.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.setPersonaRateFactor(extraPromptPersona.name, 0.5f + p / 100f)
        })
    }

    private fun selectExtraPersona(persona: Persona) {
        extraPromptPersona = persona
        val override = prefs.promptOverride(persona.name)
        binding.overridePromptSwitch.isChecked = override.isNotBlank()
        binding.extraPromptInput.setText(
            if (override.isNotBlank()) override else prefs.extraPrompt(persona.name)
        )
        binding.seekPersonaPitch.progress =
            ((prefs.personaPitchFactor(persona.name) - 0.5f) * 100).toInt().coerceIn(0, 150)
        binding.seekPersonaRate.progress =
            ((prefs.personaRateFactor(persona.name) - 0.5f) * 100).toInt().coerceIn(0, 150)
        binding.extraPersonaStacy.alpha = if (persona == Persona.STACY) 1.0f else 0.6f
        binding.extraPersonaAlpha.alpha = if (persona == Persona.ALPHA) 1.0f else 0.6f
        binding.extraPersonaNexus.alpha = if (persona == Persona.NEXUS) 1.0f else 0.6f
        binding.extraPersonaKitty.alpha = if (persona == Persona.KITTY) 1.0f else 0.6f
    }

    private fun simpleSeek(onChange: (Int) -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }

    // ---------- Cloud API ----------

    private fun setupApi() {
        binding.apiBaseInput.setText(prefs.apiBase)
        binding.apiKeyInput.setText(prefs.apiKey)
        binding.apiModelInput.setText(prefs.apiModel)
        // Tapjacking: ignore touches while an overlay window is on top
        binding.apiKeyInput.setFilterTouchesWhenObscured(true)
        binding.saveApiButton.setFilterTouchesWhenObscured(true)
        binding.saveApiButton.setOnClickListener {
            prefs.apiBase = binding.apiBaseInput.text?.toString().orEmpty()
                .ifBlank { Prefs.DEFAULT_API_BASE }
            prefs.apiKey = binding.apiKeyInput.text?.toString().orEmpty()
            prefs.apiModel = binding.apiModelInput.text?.toString().orEmpty()
                .ifBlank { Prefs.DEFAULT_MODEL }
            // A saved key means he wants the cloud: phone-first off
            prefs.preferLocal = false
            binding.preferLocalSwitch.isChecked = false
            refreshCloudStatus()
            Toast.makeText(this, getString(R.string.saved), Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- Cloud provider (Gemini / OpenRouter / custom) ----------

    private fun setupCloud() {
        refreshCloudStatus()
        binding.cloudGeminiButton.setOnClickListener { selectProvider(CloudProviders.GEMINI) }
        binding.cloudOpenRouterButton.setOnClickListener {
            selectProvider(CloudProviders.OPENROUTER)
        }
        binding.cloudCustomButton.setOnClickListener { selectProvider(CloudProviders.CUSTOM) }
        binding.cloudKeyLinkButton.setOnClickListener {
            val p = CloudProviders.byId(prefs.cloudProvider)
            if (p.signupUrl.isBlank()) {
                Toast.makeText(
                    this,
                    "المزوّد ده انت اللي بتجيب منه المفتاح - حطه تحت",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(p.signupUrl)))
                }
            }
        }
        binding.cloudModelsButton.setOnClickListener { pickCloudModel() }
        binding.cloudSetupButton.setOnClickListener {
            startActivity(Intent(this, CloudSetupActivity::class.java))
        }
        binding.cloudGuideButton.setOnClickListener {
            startActivity(Intent(this, GuideActivity::class.java))
        }
        binding.cloudLocalOnlySwitch.isChecked = prefs.chatLocalOnly
        binding.cloudLocalOnlySwitch.setOnCheckedChangeListener { _, checked ->
            prefs.chatLocalOnly = checked
            refreshCloudStatus()
        }
    }

    private fun selectProvider(id: String) {
        prefs.cloudProvider = id
        val p = CloudProviders.byId(id)
        if (id != CloudProviders.CUSTOM) {
            // Presets fill the URL and a working model, so nothing is typed by hand
            prefs.apiBase = p.baseUrl
            prefs.apiModel = p.fallbackModel
            prefs.cloudModel = ""
            binding.apiBaseInput.setText(p.baseUrl)
            binding.apiModelInput.setText(p.fallbackModel)
        }
        // Choosing a cloud provider means "use it": the phone-first flag off
        prefs.preferLocal = false
        binding.preferLocalSwitch.isChecked = false
        refreshCloudStatus()
        Toast.makeText(this, "المزوّد: ${p.label}", Toast.LENGTH_SHORT).show()
    }

    private fun refreshCloudStatus() {
        val p = CloudProviders.byId(prefs.cloudProvider)
        val keyState = if (prefs.apiKey.isBlank()) "مفيش مفتاح لسه" else "المفتاح متسجل ✅"
        binding.cloudStatusText.text =
            "${p.label} · ${prefs.effectiveCloudModel()} · $keyState"
        binding.cloudPrivacyText.text = p.privacyNote
        binding.cloudLocalOnlySwitch.isChecked = prefs.chatLocalOnly
    }

    /** The provider's own live model list - never a hardcoded guess. */
    private fun pickCloudModel() {
        if (prefs.apiKey.isBlank()) {
            Toast.makeText(this, "حط المفتاح الأول عشان أجيب قائمة الموديلات", Toast.LENGTH_LONG)
                .show()
            return
        }
        lifecycleScope.launch {
            binding.cloudModelsButton.isEnabled = false
            binding.cloudModelsButton.text = "بيجيب القائمة…"
            val models = aiClient.listModels()
            binding.cloudModelsButton.isEnabled = true
            binding.cloudModelsButton.text = "اختار الموديل"
            val chatModels = models
                .filterNot {
                    it.contains("embed", true) || it.contains("whisper", true) ||
                        it.contains("tts", true) || it.contains("image", true)
                }
                .sorted()
            if (chatModels.isEmpty()) {
                Toast.makeText(
                    this@MoreActivity,
                    "مش قادر أجيب القائمة من المزوّد. اكتب اسم الموديل في الخانة فوق.",
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            val shown = chatModels.take(80).toTypedArray()
            AlertDialog.Builder(this@MoreActivity)
                .setTitle("اختار الموديل (${shown.size})")
                .setItems(shown) { _, which ->
                    prefs.cloudModel = shown[which]
                    binding.apiModelInput.setText(shown[which])
                    refreshCloudStatus()
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }
    }

    // ---------- Default assistant ----------

    private fun setupAssistant() {
        binding.setAssistantButton.setOnClickListener { requestAssistantRole() }
        refreshAssistantStatus()
    }

    private fun requestAssistantRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (!roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                    roleLauncher.launch(
                        roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                    )
                } else {
                    refreshAssistantStatus()
                }
                return
            }
        }
        startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
    }

    private fun refreshAssistantStatus() {
        val held = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            getSystemService(RoleManager::class.java)
                ?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        binding.assistantStatus.text =
            if (held) getString(R.string.assistant_is_default)
            else getString(R.string.assistant_explain)
    }

    // ---------- Voice ----------

    private fun setupVoice() {
        binding.ttsSwitch.isChecked = prefs.ttsEnabled
        binding.ttsSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.ttsEnabled = checked
        }
        refreshVoiceLangButtons()
        binding.langArabicButton.setOnClickListener {
            prefs.voiceLanguage = "ar-EG"
            refreshVoiceLangButtons()
        }
        binding.langEnglishButton.setOnClickListener {
            prefs.voiceLanguage = "en-US"
            refreshVoiceLangButtons()
        }

        VoiceManager.init(this)
        binding.seekVoiceSpeed.progress =
            ((prefs.voiceSpeed - 0.5f) * 100).toInt().coerceIn(0, 150)
        binding.voiceSpeedValue.text =
            "Voice speed: %.2fx".format(Locale.US, prefs.voiceSpeed)
        binding.seekVoiceSpeed.setOnSeekBarChangeListener(simpleSeek { p ->
            val v = p / 100f + 0.5f
            prefs.voiceSpeed = v
            binding.voiceSpeedValue.text = "Voice speed: %.2fx".format(Locale.US, v)
        })
        binding.voicePickerButton.setOnClickListener { showVoicePicker() }
        binding.voiceTestStacy.setOnClickListener { testVoice(Persona.STACY) }
        binding.voiceTestAlpha.setOnClickListener { testVoice(Persona.ALPHA) }
        binding.voiceTestNexus.setOnClickListener { testVoice(Persona.NEXUS) }
        binding.voiceTestKitty.setOnClickListener { testVoice(Persona.KITTY) }

        binding.hdVoiceSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.neuralVoiceEnabled = checked
            refreshHdVoiceStatus()
        }
        binding.hdVoiceButton.setOnClickListener {
            if (modelManager.isDownloaded(ModelCatalog.VOICE_ID)) {
                VoiceManager.speak(
                    this, "أهلاً بيك في ألفا! الصوت ده بيشتغل على موبايلك من غير نت خالص.",
                    Persona.KITTY, 1.0f, 1.0f
                )
            } else {
                DownloadService.start(this, ModelCatalog.VOICE_ID)
                Toast.makeText(this, "Downloading HD voice in the background…", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Lists the installed Android TTS voices for the current language. */
    private fun showVoicePicker() {
        VoiceManager.init(this)
        // Voices may take a moment after init; read them on the next frame
        binding.root.postDelayed({
            val ar = prefs.voiceLanguage.startsWith("ar")
            val lang = if (ar) "ar" else "en"
            val voices = VoiceManager.installedVoices(lang)
            if (voices.isEmpty()) {
                Toast.makeText(
                    this, "No offline voices found for $lang on this device",
                    Toast.LENGTH_SHORT
                ).show()
                return@postDelayed
            }
            val names = arrayOf("Auto (best quality)") + voices.toTypedArray()
            val current = prefs.selectedVoiceName
            val checked = if (current.isEmpty()) 0 else names.indexOf(current).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Android voice (${if (ar) "عربي" else "English"})")
                .setSingleChoiceItems(names, checked) { dialog, which ->
                    prefs.selectedVoiceName = if (which == 0) "" else names[which]
                    Toast.makeText(
                        this,
                        if (which == 0) "Auto voice" else "Voice: ${names[which]}",
                        Toast.LENGTH_SHORT
                    ).show()
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }, 300)
    }

    private fun testVoice(persona: Persona) {
        val arabic = prefs.voiceLanguage.startsWith("ar")
        val line = when (persona) {
            Persona.STACY -> if (arabic) "أهلاً! أنا ستايسي، معلمتك في كل المواد الدراسية." else "Hi! I'm Stacy, your teacher for every subject."
            Persona.ALPHA -> if (arabic) "أنا ألفا، مبرمجك الشخصي." else "I'm Alpha, your personal programmer."
            Persona.NEXUS -> if (arabic) "أنا نيكسوس، خبير التكنولوجيا والأجهزة." else "I'm Nexus, your tech and gadgets expert."
            Persona.KITTY -> if (arabic) "مياو! أنا كيتي، صاحبتك للهزار والكلام الحلو." else "Meow! I'm Kitty, your playful companion."
        }
        VoiceManager.speak(this, line, persona, persona.voiceRate, persona.voicePitch)
    }

    // ---------- Background mode ----------

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                enableBackground(true)
            } else {
                bgSwitchGuard = true
                binding.bgListeningSwitch.isChecked = false
                bgSwitchGuard = false
            }
        }

    /** True while the switch is being set from code (no listener reaction). */
    private var bgSwitchGuard = false

    private fun setupBackground() {
        bgSwitchGuard = true
        binding.bgListeningSwitch.isChecked = prefs.backgroundListening
        bgSwitchGuard = false
        binding.wakeWordSwitch.isChecked = prefs.wakeWordEnabled
        binding.wakeWordSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.wakeWordEnabled = checked
        }
        refreshBgPersonaButtons()
        binding.bgPersonaStacy.setOnClickListener { setBgPersona("STACY") }
        binding.bgPersonaAlpha.setOnClickListener { setBgPersona("ALPHA") }
        binding.bgPersonaNexus.setOnClickListener { setBgPersona("NEXUS") }
        binding.bgPersonaKitty.setOnClickListener { setBgPersona("KITTY") }
        binding.bgListeningSwitch.setOnCheckedChangeListener { _, checked ->
            if (bgSwitchGuard) return@setOnCheckedChangeListener
            if (checked) {
                if (androidx.core.content.ContextCompat.checkSelfPermission(
                        this, android.Manifest.permission.RECORD_AUDIO
                    ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    micPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                } else {
                    enableBackground(true)
                }
            } else {
                enableBackground(false)
            }
        }
    }

    private fun enableBackground(on: Boolean) {
        prefs.backgroundListening = on
        if (on) AssistantService.start(this) else AssistantService.stop(this)
        Toast.makeText(
            this,
            if (on) "Background listening on - the mic pauses while Alpha speaks"
            else "Background listening off",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setBgPersona(name: String) {
        prefs.backgroundPersona = name
        refreshBgPersonaButtons()
    }

    private fun refreshBgPersonaButtons() {
        val current = prefs.backgroundPersona
        binding.bgPersonaStacy.alpha = if (current == "STACY") 1.0f else 0.6f
        binding.bgPersonaAlpha.alpha = if (current == "ALPHA") 1.0f else 0.6f
        binding.bgPersonaNexus.alpha = if (current == "NEXUS") 1.0f else 0.6f
        binding.bgPersonaKitty.alpha = if (current == "KITTY") 1.0f else 0.6f
    }

    private fun refreshHdVoiceStatus() {
        val downloaded = modelManager.isDownloaded(ModelCatalog.VOICE_ID)
        binding.hdVoiceStatus.text = when {
            downloaded && prefs.neuralVoiceEnabled ->
                "HD voice active ✓ Arabic replies use the neural on-device voice."
            downloaded -> "HD voice downloaded. Turn the switch on to use it."
            else -> "Not downloaded (${ModelCatalog.formatSize(ModelCatalog.VOICE_TOTAL_BYTES)}). A natural neural Arabic voice that runs fully on-device."
        }
        binding.hdVoiceSwitch.isEnabled = downloaded
        binding.hdVoiceSwitch.isChecked = downloaded && prefs.neuralVoiceEnabled
        binding.hdVoiceButton.text =
            if (downloaded) "Test HD voice" else "Download HD voice"
    }

    private fun refreshVoiceLangButtons() {
        val ar = prefs.voiceLanguage.startsWith("ar")
        binding.langArabicButton.isEnabled = !ar
        binding.langEnglishButton.isEnabled = ar
        binding.langArabicButton.alpha = if (ar) 1.0f else 0.6f
        binding.langEnglishButton.alpha = if (ar) 0.6f else 1.0f
    }

    // ---------- Storage ----------

    private fun setupStorage() {
        refreshStorageText()
        binding.backupSettingsButton.setOnClickListener { backupSettings() }
        binding.deleteAllModelsButton.setOnClickListener {
            val used = modelManager.storageUsedBytes()
            AlertDialog.Builder(this)
                .setTitle("Delete the downloaded voice pack?")
                .setMessage("This frees ${ModelCatalog.formatSize(used)} of storage (the HD voice). Chats are kept; it can be downloaded again.")
                .setPositiveButton("Delete") { _, _ ->
                    modelManager.deleteAllModels()
                    refreshStorageText()
                    Toast.makeText(this, "All models deleted", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        binding.clearChatsButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Clear all chat history?")
                .setMessage("Conversations with every character will be erased. Models are kept.")
                .setPositiveButton("Clear") { _, _ ->
                    Persona.values().forEach { prefs.clearChatHistory(it.name) }
                    Toast.makeText(this, "Chat history cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    /**
     * Dumps all settings to a readable JSON file in Downloads. The API key is
     * deliberately excluded so a shared backup never leaks credentials.
     */
    private fun backupSettings() {
        runCatching {
            val prefsMap = getSharedPreferences("alpha_ai_prefs", MODE_PRIVATE).all
            val json = org.json.JSONObject()
            prefsMap.forEach { (k, v) ->
                if (!k.contains("api_key", ignoreCase = true)) json.put(k, v?.toString() ?: "")
            }
            val payload = org.json.JSONObject().apply {
                put("app", "Alpha AI")
                put("version", appVersion())
                put("exported_at", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                    .format(java.util.Date()))
                put("settings", json)
            }.toString(2)
            val name = "AlphaAI-settings-" +
                java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                    .format(java.util.Date()) + ".json"
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/json")
            }
            val uri = contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: error("no uri")
            contentResolver.openOutputStream(uri)?.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "Backed up to Downloads: $name", Toast.LENGTH_LONG).show()
        }.onFailure {
            Toast.makeText(this, "Backup failed: ${it.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshStorageText() {
        binding.modelsStorageText.text =
            "On-device files: ${ModelCatalog.formatSize(modelManager.storageUsedBytes())}"
        val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        binding.freeRamText.text =
            "Free RAM now: ${ModelCatalog.formatSize(info.availMem)} of " +
                "${ModelCatalog.formatSize(info.totalMem)}"
        refreshBlockedText()
    }

    private fun refreshBlockedText() {
        val blocked = CrashLogger.blockedModels(this)
        binding.blockedModelsText.text =
            if (blocked.isEmpty()) ""
            else "Blocked (crashed before): " + blocked.mapNotNull {
                ModelCatalog.modelById(it)?.displayName ?: it
            }.joinToString(", ")
    }

    // ---------- v5 settings ----------

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    }.getOrDefault("?")

    private fun setupV5() {
        // Engine: auto threads / auto context / warmup / history window
        binding.autoThreadsSwitch.isChecked = prefs.autoThreads
        binding.seekThreads.isEnabled = !prefs.autoThreads
        binding.autoThreadsSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.autoThreads = checked
            binding.seekThreads.isEnabled = !checked
        }
        binding.autoContextSwitch.isChecked = prefs.autoContext
        binding.seekContext.isEnabled = !prefs.autoContext
        binding.autoContextSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.autoContext = checked
            binding.seekContext.isEnabled = !checked
        }
        binding.warmupSwitch.isChecked = prefs.warmupModel
        binding.warmupSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.warmupModel = checked
        }
        fun historyLabel(v: Int) = "Memory: last $v turns"
        binding.seekHistory.progress = (prefs.historyTurns - 2).coerceIn(0, 10)
        binding.historyValue.text = historyLabel(prefs.historyTurns)
        binding.seekHistory.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.historyTurns = p + 2
            binding.historyValue.text = historyLabel(prefs.historyTurns)
        })

        // Voice pitch
        fun pitchLabel(v: Float) = "Voice pitch: %.2fx".format(java.util.Locale.US, v)
        binding.seekVoicePitch.progress = ((prefs.voicePitch - 0.5f) * 100).toInt().coerceIn(0, 150)
        binding.voicePitchValue.text = pitchLabel(prefs.voicePitch)
        binding.seekVoicePitch.setOnSeekBarChangeListener(simpleSeek { p ->
            prefs.voicePitch = 0.5f + p / 100f
            binding.voicePitchValue.text = pitchLabel(prefs.voicePitch)
        })
        binding.speakTypedSwitch.isChecked = prefs.speakTypedReplies
        binding.speakTypedSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.speakTypedReplies = checked
        }
        binding.beepSwitch.isChecked = prefs.listeningBeep
        binding.beepSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.listeningBeep = checked
        }

        // Theme
        fun applyTheme(mode: String) {
            prefs.themeMode = mode
            androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
                when (mode) {
                    "dark" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                    "light" -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                    else -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            )
        }
        binding.themeSystemButton.setOnClickListener { applyTheme("system") }
        binding.themeDarkButton.setOnClickListener { applyTheme("dark") }
        binding.themeLightButton.setOnClickListener { applyTheme("light") }

        // Default persona
        fun setDef(name: String) {
            prefs.defaultPersona = name
            Toast.makeText(this, "Default: $name", Toast.LENGTH_SHORT).show()
        }
        binding.defPersonaStacy.setOnClickListener { setDef("STACY") }
        binding.defPersonaAlpha.setOnClickListener { setDef("ALPHA") }
        binding.defPersonaNexus.setOnClickListener { setDef("NEXUS") }
        binding.defPersonaKitty.setOnClickListener { setDef("KITTY") }

        // Start screen
        binding.startChatSwitch.isChecked = prefs.startScreen == "chat"
        binding.startChatSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.startScreen = if (checked) "chat" else "home"
        }

        // Haptics
        binding.hapticsSwitch.isChecked = prefs.hapticsEnabled
        binding.hapticsSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.hapticsEnabled = checked
        }

        // Battery optimization exemption (keeps background mode alive)
        binding.batteryOptButton.setOnClickListener {
            runCatching {
                val intent = Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                ).apply {
                    data = android.net.Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }.onFailure {
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        // Reset settings
        binding.resetSettingsButton.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Reset all settings?")
                .setMessage("Every setting goes back to default. Models, chats and API key are kept.")
                .setPositiveButton("Reset") { _, _ ->
                    prefs.resetSettings()
                    recreate()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        // Full self-test: one tap prints every broken thing with a reason
        binding.diagnosticsButton.setOnClickListener {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        }

        // Crash report / log viewer. Always offers a file: a wrong reply leaves
        // no crash, and that log is what explains it.
        binding.crashReportButton.setOnClickListener {
            val report = CrashLogger.pendingReport(this)
            val shown = report ?: (AppLog.dump().ifBlank { "مفيش حاجة مسجلة لسه." })
            AlertDialog.Builder(this)
                .setTitle(if (report != null) "آخر كراش" else "سجل التطبيق")
                .setMessage(if (shown.length > 1800) shown.take(1800) + "\n…" else shown)
                .setPositiveButton("شارك سجل الأخطاء") { _, _ ->
                    shareCrashLog(shown)
                }
                .setNeutralButton("نسخ") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", shown))
                    Toast.makeText(this, "اتنسخ", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(if (report != null) "امسح" else "تمام") { _, _ ->
                    if (report != null) CrashLogger.clearReports(this)
                }
                .show()
        }

        // What the app is, and what every error message means.
        binding.appGuideButton.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("تعريف التطبيق")
                .setMessage(AppGuide.pageText())
                .setPositiveButton("تمام", null)
                .show()
        }

        binding.voiceSettingsButton.setOnClickListener {
            startActivity(Intent(this, VoiceSettingsActivity::class.java))
        }

        binding.voiceHistoryButton.setOnClickListener {
            startActivity(Intent(this, VoiceHistoryActivity::class.java))
        }

        // Update check: queries the GitHub releases API, one-tap in-app update
        binding.checkUpdateButton.setOnClickListener { checkForUpdate(manual = true) }

        // Privacy: everything stays on-device - show the full story
        binding.privacyButton.setOnClickListener { showPrivacyPage() }

        // Feedback
        binding.feedbackButton.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        android.net.Uri.parse(
                            "https://github.com/moazmmu988-wq/Alpha-AI-Android/issues/new"
                        )
                    )
                )
            }
        }

        // Cleanup incomplete downloads
        binding.cleanupPartialsButton.setOnClickListener {
            val freed = modelManager.cleanupPartials()
            Toast.makeText(
                this,
                if (freed > 0) "Freed ${ModelCatalog.formatSize(freed)}"
                else "Nothing to clean",
                Toast.LENGTH_SHORT
            ).show()
            refreshStorageText()
        }

        // Unblock models
        binding.unblockModelsButton.setOnClickListener {
            CrashLogger.unblockAll(this)
            refreshBlockedText()
            Toast.makeText(this, "All models unblocked", Toast.LENGTH_SHORT).show()
        }
    }

    /** Manual update check with visible result. */
    private fun checkForUpdate(manual: Boolean) {
        val current = appVersion()
        Toast.makeText(this, "Checking for updates…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val update = UpdateChecker.check(current)
            if (update == null) {
                if (manual) {
                    AlertDialog.Builder(this@MoreActivity)
                        .setTitle("Alpha AI v$current")
                        .setMessage("دي أحدث نسخة ✅\nYou're on the latest version.")
                        .setPositiveButton("OK", null)
                        .show()
                }
                return@launch
            }
            AlertDialog.Builder(this@MoreActivity)
                .setTitle("تحديث جديد: v${update.version} 🎉")
                .setMessage(
                    "النسخة الحالية: v$current\n\n" +
                        update.notes.ifBlank { "اضغط تحديث للتحميل والتثبيت." }
                )
                .setPositiveButton("حدّث دلوقتي") { _, _ ->
                    UpdateChecker.downloadAndInstall(this@MoreActivity, update)
                }
                .setNegativeButton("بعدين", null)
                .show()
        }
    }

    /** The privacy story: what runs where, in plain Egyptian Arabic. */
    private fun showPrivacyPage() {
        AlertDialog.Builder(this)
            .setTitle("الخصوصية في Alpha AI 🔒")
            .setMessage(
                "• الشات والردود: النص بيتبعت لمزوّد الذكاء الاصطناعي بمفتاحك انت، " +
                    "والرد بيرجع على موبايلك. مفيش سيرفر تاني في النص.\n" +
                    "• الصوت: التعرف على الكلام بيتم على الجهاز. النطق بصوت HD بيتم على " +
                    "الجهاز كمان بعد ما تحمّل حزمة الصوت.\n" +
                    "• مفيش حسابات، مفيش تسجيل، مفيش تحليلات، مفيش إعلانات.\n" +
                    "• المحادثات متخزنة محليًا بس، وتقدر تمسحها من الإعدادات.\n" +
                    "• الإنترنت مطلوب دايمًا للردود، كمان للتحديثات وتحميل حزمة الصوت.\n\n" +
                    "Replies are generated in the cloud with your own API key; speech runs " +
                    "on your device. No accounts, no analytics, no ads. Chats stay on your phone."
            )
            .setPositiveButton("تمام", null)
            .show()
    }

    /**
     * Shares the crash report as a real file (the whole trace + the app log),
     * falling back to plain text if the file cannot be built.
     */
    private fun shareCrashLog(report: String) {
        val file = CrashLogger.reportFile(this)
        val chooser = if (file != null) {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "Alpha AI crash log")
                putExtra(Intent.EXTRA_TEXT, report.take(1500))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Alpha AI crash report")
                putExtra(Intent.EXTRA_TEXT, report)
            }
        }
        runCatching {
            startActivity(Intent.createChooser(chooser, "شارك سجل الأخطاء"))
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHdVoiceStatus()
        refreshStorageText()
        refreshAccessibilityStatus()
        refreshLanguageButtons()
        refreshBgPersonaButtons()
        bgSwitchGuard = true
        binding.bgListeningSwitch.isChecked = prefs.backgroundListening
        bgSwitchGuard = false
    }


}
