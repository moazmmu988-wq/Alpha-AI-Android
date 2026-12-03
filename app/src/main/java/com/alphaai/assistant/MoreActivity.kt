package com.alphaai.assistant

import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityMoreBinding
import java.util.Locale

class MoreActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMoreBinding
    private lateinit var prefs: Prefs
    private lateinit var modelManager: ModelManager
    private var testTts: TextToSpeech? = null

    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshAssistantStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMoreBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        modelManager = ModelManager(this, prefs)

        binding.backButton.setOnClickListener { finish() }

        setupLocalAi()
        setupApi()
        setupAssistant()
        setupVoice()
        setupStorage()

        binding.aboutText.text =
            "Alpha AI v2.0\nYour intelligent companion - on-device and cloud AI.\n" +
                "Kitty · Stacy · Alpha · Nexus\n" +
                "Local inference powered by llama.cpp.\n" +
                "Models from Hugging Face (Qwen2.5 family)."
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
        binding.saveApiButton.setOnClickListener {
            prefs.apiBase = binding.apiBaseInput.text?.toString().orEmpty()
                .ifBlank { Prefs.DEFAULT_API_BASE }
            prefs.apiKey = binding.apiKeyInput.text?.toString().orEmpty()
            prefs.apiModel = binding.apiModelInput.text?.toString().orEmpty()
                .ifBlank { Prefs.DEFAULT_MODEL }
            Toast.makeText(this, getString(R.string.saved), Toast.LENGTH_SHORT).show()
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

        testTts = TextToSpeech(this) { }
        binding.voiceTestStacy.setOnClickListener { testVoice(Persona.STACY) }
        binding.voiceTestAlpha.setOnClickListener { testVoice(Persona.ALPHA) }
        binding.voiceTestNexus.setOnClickListener { testVoice(Persona.NEXUS) }
        binding.voiceTestKitty.setOnClickListener { testVoice(Persona.KITTY) }
    }

    private fun testVoice(persona: Persona) {
        val engine = testTts ?: return
        val arabic = prefs.voiceLanguage.startsWith("ar")
        engine.language = if (arabic) Locale("ar", "EG") else Locale.US
        engine.setPitch(persona.voicePitch)
        engine.setSpeechRate(persona.voiceRate)
        val line = when (persona) {
            Persona.STACY -> if (arabic) "أهلاً! أنا ستايسي، معلمتك في كل المواد." else "Hi! I'm Stacy, your teacher for every subject."
            Persona.ALPHA -> if (arabic) "أنا ألفا، مبرمجك الشخصي." else "I'm Alpha, your personal programmer."
            Persona.NEXUS -> if (arabic) "أنا نيكسوس، خبير العلوم والرياضيات." else "I'm Nexus, your science and math expert."
            Persona.KITTY -> if (arabic) "مياو! أنا كيتي، صاحبتك للهزار والكلام الحلو." else "Meow! I'm Kitty, your playful companion."
        }
        engine.speak(line, TextToSpeech.QUEUE_FLUSH, null, "voice_test")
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
        binding.deleteAllModelsButton.setOnClickListener {
            val used = modelManager.modelsStorageUsed()
            AlertDialog.Builder(this)
                .setTitle("Delete all on-device models?")
                .setMessage("This frees ${ModelCatalog.formatSize(used)} of storage. Chats are kept; models can be downloaded again anytime.")
                .setPositiveButton("Delete all") { _, _ ->
                    LlmEngine.release()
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

    private fun refreshStorageText() {
        binding.modelsStorageText.text =
            "On-device models: ${ModelCatalog.formatSize(modelManager.modelsStorageUsed())}"
    }

    override fun onDestroy() {
        testTts?.stop()
        testTts?.shutdown()
        super.onDestroy()
    }
}
