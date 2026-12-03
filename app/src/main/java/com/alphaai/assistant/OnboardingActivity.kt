package com.alphaai.assistant

import android.app.ActivityManager
import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityOnboardingBinding

/**
 * First-run onboarding in three short pages:
 * 1. Welcome - what Alpha AI is.
 * 2. Brain - the model recommended for THIS phone's RAM, one tap to download.
 * 3. Permissions + optional default-assistant role.
 * Shows once; "permissionsAsked" stays the fallback for existing installs.
 */
class OnboardingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOnboardingBinding
    private lateinit var prefs: Prefs
    private var page = 0

    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private val roleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        val recommended = ModelCatalog.recommendedFor(deviceRamBytes())
        binding.onboardingModelText.text =
            "موبايلك فيه ${ModelCatalog.formatSize(deviceRamBytes())} رام، فالأنسب ليك:\n\n" +
                "${recommended.displayName} (${recommended.quant})\n" +
                "الحجم: ${ModelCatalog.formatSize(recommended.totalBytes)}\n\n" +
                "موديل واحد بيشتغل مع كل الشخصيات - كيتي وستايسي وألفا ونيكسوس."
        binding.onboardingDownloadButton.text =
            "نزل ${recommended.displayName} (${ModelCatalog.formatSize(recommended.totalBytes)})"
        binding.onboardingDownloadButton.setOnClickListener {
            DownloadService.start(this, recommended.id)
            binding.onboardingDownloadButton.text = "بيتحمل في الخلفية ✅"
            binding.onboardingDownloadButton.isEnabled = false
        }
        binding.onboardingVoiceButton.setOnClickListener {
            DownloadService.start(this, ModelCatalog.VOICE_ID)
            binding.onboardingVoiceButton.text = "الصوت بيتحمل في الخلفية ✅"
            binding.onboardingVoiceButton.isEnabled = false
        }

        binding.onboardingPermissionsButton.setOnClickListener {
            permissionsLauncher.launch(allRuntimePermissions().toTypedArray())
        }
        binding.onboardingAssistantButton.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) &&
                    !rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)
                ) {
                    runCatching {
                        roleLauncher.launch(rm.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                    }
                    return@setOnClickListener
                }
            }
            runCatching {
                startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS
                    )
                )
            }
        }

        binding.onboardingSkip.setOnClickListener { finishOnboarding() }
        binding.onboardingNextButton.setOnClickListener {
            when (page) {
                0 -> showPage(1)
                1 -> showPage(2)
                else -> finishOnboarding()
            }
        }
    }

    private fun showPage(n: Int) {
        page = n
        binding.pageWelcome.visibility = if (n == 0) View.VISIBLE else View.GONE
        binding.pageModel.visibility = if (n == 1) View.VISIBLE else View.GONE
        binding.pageSetup.visibility = if (n == 2) View.VISIBLE else View.GONE
        binding.onboardingDots.text = when (n) {
            0 -> "● ○ ○"
            1 -> "○ ● ○"
            else -> "○ ○ ●"
        }
        binding.onboardingNextButton.text =
            if (n == 2) "يلا نبدأ 🚀" else "التالي"
    }

    private fun finishOnboarding() {
        prefs.onboardingDone = true
        prefs.permissionsAsked = true
        finish()
    }

    private fun deviceRamBytes(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    private fun allRuntimePermissions(): List<String> {
        val perms = mutableListOf(
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.READ_CONTACTS,
            android.Manifest.permission.CALL_PHONE,
            android.Manifest.permission.POST_NOTIFICATIONS
        )
        return perms
    }
}
