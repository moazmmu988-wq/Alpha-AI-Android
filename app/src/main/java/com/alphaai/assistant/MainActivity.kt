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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        // First run: onboarding before anything else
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

        val recommended = ModelCatalog.recommendedFor(deviceRamBytes())
        val labelFor: (Persona) -> String = { _ ->
            "${recommended.displayName} · ${ModelCatalog.formatSize(recommended.totalBytes)} · ${recommended.ramLabel}"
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
        binding.downloadModelsButton.setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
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
            startActivity(Intent(this, ModelsActivity::class.java))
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
        // Block the model that was loading/running when the process died.
        // Only a leftover from a risky native operation earns a block -
        // a download breadcrumb just means the user swiped the app away.
        var degradedNote: String? = null
        if (CrashLogger.breadcrumbIsNativeRisk(this)) {
            CrashLogger.breadcrumbModelId(this)?.let { crashedId ->
                val name = ModelCatalog.modelById(crashedId)?.displayName ?: crashedId
                val kills = prefs.bumpKillCount(crashedId)
                if (kills >= 3) {
                    // Three kills is a pattern: stop loading it on this phone
                    CrashLogger.blockModel(this, crashedId, "process died $kills times")
                    val mm = ModelManager(this, prefs)
                    val replacement = ModelCatalog.MODELS
                        .filter { it.id != crashedId }
                        .filter { mm.isDownloaded(it.id) }
                        .filter { it.id !in CrashLogger.blockedModels(this) }
                        .maxByOrNull { it.totalBytes }
                    if (prefs.activeModelId == crashedId) prefs.activeModelId = replacement?.id
                    degradedNote = "الموبايل قفل التطبيق 3 مرات وهو شغال على $name، فمنعته " +
                        "عشان ميكراشش تاني. جرب موديل أخف من تاب Models."
                } else {
                    // First or second time: retry lighter, keep the model
                    prefs.setModelDegraded(crashedId, true)
                    degradedNote = "الموبايل قفل التطبيق آخر مرة وهو شغال على $name " +
                        "(الرام قربت تخلص). هشغّله تاني بوضع موفر للذاكرة: context أصغر " +
                        "وthreads أقل - أبطأ شوية بس مش هيقفل."
                }
            }
        }
        val short = if (report.length > 1600) report.take(1600) + "\n…" else report
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Alpha AI قفل لوحده المرة اللي فاتت")
            .setMessage(
                (degradedNote ?: "التطبيق اتقفل بشكل غير متوقع آخر مرة.") +
                    "\n\nابعت التقرير ده لو المشكلة اتكررت:\n\n" + short
            )
            .setPositiveButton("نسخ التقرير") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("Alpha AI crash report", report)
                )
                CrashLogger.clearReports(this)
            }
            .setNeutralButton("مشاركة") { _, _ ->
                runCatching {
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, report)
                            },
                            "Alpha AI crash report"
                        )
                    )
                }
                CrashLogger.clearReports(this)
            }
            .setNegativeButton("تمام") { _, _ -> CrashLogger.clearReports(this) }
            .show()
    }

    /** Every runtime permission the app can use, batched into one request. */
    private fun allRuntimePermissions(): Array<String> {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.READ_MEDIA_IMAGES
            perms += Manifest.permission.READ_MEDIA_VIDEO
            perms += Manifest.permission.READ_MEDIA_AUDIO
        } else {
            perms += Manifest.permission.READ_EXTERNAL_STORAGE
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
