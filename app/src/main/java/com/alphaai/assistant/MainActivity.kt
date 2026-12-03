package com.alphaai.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.alphaai.assistant.databinding.ActivityMainBinding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs

    private val allPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onResume() {
        super.onResume()
        AppForeground.enter()
    }

    override fun onPause() {
        AppForeground.leave()
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            binding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(binding.root)
            prefs = Prefs(this)
            setUp()
            setUpBubbleButton()
            runCatching { SafeMode.promptIfActive(this) }
        } catch (t: Throwable) {
            // Building the first screen must never close the app: show a plain
            // screen with the share button, and keep the trace.
            runCatching {
                AppLog.add("app", "main screen failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            runCatching { CrashLogger.saveCrash(this, Thread.currentThread(), t) }
            showFallbackScreen()
        }
    }

    /**
     * "الأيقونة العايمة" on the home screen: one tap to the permission, then
     * one tap to show it. Nobody should have to hunt for a switch.
     */
    private fun setUpBubbleButton() {
        runCatching {
            binding.bubbleButton.setOnClickListener {
                if (!BubbleService.canOverlay(this)) {
                    android.widget.Toast.makeText(
                        this,
                        "محتاج إذن الظهور فوق التطبيقات الأول",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    runCatching { startActivity(BubbleService.overlaySettingsIntent(this)) }
                    return@setOnClickListener
                }
                prefs.bubbleEnabled = true
                val ok = BubbleService.ensureStarted(this)
                android.widget.Toast.makeText(
                    this,
                    if (ok) "الأيقونة العايمة ظهرت ✅"
                    else "الأيقونة مش عايزة تظهر، جرب تقفل التطبيق وتفتحه تاني",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** A screen that always works, so a broken start is visible and reportable. */
    private fun showFallbackScreen() {
        runCatching {
            val view = android.widget.TextView(this).apply {
                text = "حصل خطأ والتطبيق مش قادر يفتح الشاشة الرئيسية.\n" +
                    "دوس تحت وابعتلي السجل وأنا أصلحه."
                textSize = 17f
                setPadding(48, 160, 48, 48)
            }
            val button = android.widget.Button(this).apply {
                text = "شارك سجل الأخطاء"
                setOnClickListener {
                    runCatching {
                        val file = CrashLogger.reportFile(this@MainActivity) ?: return@setOnClickListener
                        val uri = androidx.core.content.FileProvider.getUriForFile(
                            this@MainActivity, "$packageName.fileprovider", file
                        )
                        startActivity(
                            Intent.createChooser(
                                Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                },
                                "شارك سجل الأخطاء"
                            )
                        )
                    }
                }
            }
            val root = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(view)
                addView(button)
            }
            setContentView(root)
        }
    }

    private fun setUp() {

        // First run: no key, no app. This screen is the only door in, because
        // the people installing this will not go looking for it later.
        if (prefs.apiKey.isBlank()) {
            startActivity(
                Intent(this, CloudSetupActivity::class.java)
                    .putExtra(CloudSetupActivity.EXTRA_FIRST_RUN, true)
            )
            finish()
            return
        }
        if (!prefs.onboardingDone) {
            startActivity(Intent(this, OnboardingActivity::class.java))
        }

        showCrashReportIfAny()
        maybeCheckForUpdate()

        // Ask for every runtime permission once, on first launch
        if (!prefs.permissionsAsked) {
            prefs.permissionsAsked = true
            allPermissionsLauncher.launch(allRuntimePermissions())
        }

        val provider = CloudProviders.byId(prefs.cloudProvider)
        val labelFor: (Persona) -> String = { _ ->
            "${provider.label} · ${prefs.effectiveCloudModel()}"
        }

        // Characters carousel
        binding.charactersRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.charactersRecycler.adapter =
            CharactersAdapter(Persona.values().toList(), labelFor) { persona ->
                openChat(persona)
            }

        // Hero buttons
        binding.startChatButton.setOnClickListener { openChat(defaultPersona()) }
        // The app grid, one tap from the home screen
        binding.appsButton.setOnClickListener { AppGridSheet.show(this) }
        binding.downloadModelsButton.setOnClickListener {
            startActivity(Intent(this, CloudSetupActivity::class.java))
        }
        binding.getInTouchButton.setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }

        // Top bar
        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }

        // Bottom navigation
        binding.navHome.setOnClickListener { /* already here */ }
        binding.navChat.setOnClickListener { openChat(defaultPersona()) }
        binding.navModels.setOnClickListener {
            startActivity(Intent(this, CloudSetupActivity::class.java))
        }
        binding.navMore.setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }
        binding.centerFab.setOnClickListener { openChat(defaultPersona()) }

        showWhatsNewIfNeeded()

        // Optional: open straight into chat on app start (back lands here)
        if (prefs.startScreen == "chat") {
            openChat(defaultPersona())
        }
    }

    /** Once a day: check GitHub releases for a newer version. */
    private fun maybeCheckForUpdate() {
        val today = System.currentTimeMillis() / (24L * 60 * 60 * 1000)
        if (prefs.lastUpdateCheckDay == today) return
        prefs.lastUpdateCheckDay = today
        val current = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
        }.getOrDefault("0")
        lifecycleScope.launch {
            val update = UpdateChecker.check(current) ?: return@launch
            androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                .setTitle("تحديث جديد: Alpha AI ${update.version} 🎉")
                .setMessage(
                    "فيه نسخة أحدث من التطبيق (${update.version}).\n\n" +
                        update.notes.ifBlank { "اضغط تحديث وهيتم التحميل والتثبيت." }
                )
                .setPositiveButton("حدّث دلوقتي") { _, _ ->
                    UpdateChecker.downloadAndInstall(this@MainActivity, update)
                }
                .setNegativeButton("بعدين", null)
                .show()
        }
    }

    private fun defaultPersona(): Persona =
        runCatching { Persona.valueOf(prefs.defaultPersona) }.getOrDefault(Persona.KITTY)

    /** Once per version: a short what's-new dialog after an update. */
    private fun showWhatsNewIfNeeded() {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        }.getOrDefault("")
        if (version.isEmpty() || prefs.whatsNewShownFor == version) return
        prefs.whatsNewShownFor = version
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Alpha AI $version 🎉")
            .setMessage(
                "جديد في النسخة دي:\n" +
                    "• إصلاح كراش التحميل والرام\n" +
                    "• أوامر صوتية جديدة كتير (صوت، موسيقى، بطارية، مساحة...)\n" +
                    "• الشات بقى فيه قائمة خيارات واقتراحات وتاريخ للرسايل\n" +
                    "• إعدادات أكتر للمحرك والصوت والثيم\n" +
                    "• وضع الخلفية بقى أذكى وآمن\n\n" +
                    "New in this version: crash fixes, 23 new voice commands, " +
                    "chat options menu, engine & voice settings, smarter background mode."
            )
            .setPositiveButton("تمام") { _, _ -> }
            .show()
    }

    /**
     * If the previous run crashed (Java crash saved, or a leftover native
     * breadcrumb), show the report once with Copy/Share so the user can send
     * it. A model that killed the process is blocked automatically.
     */
    private fun showCrashReportIfAny() {
        val report = CrashLogger.pendingReport(this) ?: return
        // There is no on-device model any more, so nothing gets blocked here:
        // the report is shown once with Copy/Share and that is all.
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("آخر مرة التطبيق اتقفل")
            .setMessage(if (report.length > 1800) report.take(1800) + "\n…" else report)
            .setPositiveButton("ابعته") { _, _ ->
                runCatching {
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "Alpha AI crash report")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }, "Share crash report"
                        )
                    )
                }
            }
            .setNegativeButton("امسحه") { _, _ -> CrashLogger.clearReports(this) }
            .show()
    }

    private fun allRuntimePermissions(): Array<String> {
        // Only what the app actually uses: the mic, the flashlight and
        // contacts lookup. Asking for SMS, calendar, location, storage and
        // bluetooth "just in case" only made the first launch look scary.
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CAMERA
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
        }
        return perms.toTypedArray()
    }

    private fun deviceRamBytes(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    private fun openChat(persona: Persona) {
        val intent = Intent(this, ChatActivity::class.java)
            .putExtra(ChatActivity.EXTRA_PERSONA, persona.name)
        startActivity(intent)
    }
}
