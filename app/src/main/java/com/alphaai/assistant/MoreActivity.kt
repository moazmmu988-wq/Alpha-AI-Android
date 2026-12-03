package com.alphaai.assistant

import android.app.role.RoleManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityMoreBinding

class MoreActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMoreBinding
    private lateinit var prefs: Prefs

    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshAssistantStatus()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMoreBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)

        binding.backButton.setOnClickListener { finish() }

        // AI API settings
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

        // Default assistant
        binding.setAssistantButton.setOnClickListener { requestAssistantRole() }
        refreshAssistantStatus()

        // Voice settings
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

        // About
        binding.aboutText.text =
            "Alpha AI v1.0\nYour intelligent companion.\nBuilt with Kotlin."
    }

    private fun requestAssistantRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                    refreshAssistantStatus()
                } else {
                    roleLauncher.launch(
                        roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT)
                    )
                }
                return
            }
        }
        // Fallback for older Android versions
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

    private fun refreshVoiceLangButtons() {
        val ar = prefs.voiceLanguage.startsWith("ar")
        binding.langArabicButton.isEnabled = !ar
        binding.langEnglishButton.isEnabled = ar
        binding.langArabicButton.alpha = if (ar) 1.0f else 0.6f
        binding.langEnglishButton.alpha = if (ar) 0.6f else 1.0f
    }
}
