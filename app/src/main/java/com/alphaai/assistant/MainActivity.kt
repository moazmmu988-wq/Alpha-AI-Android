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
        showCrashReportIfAny()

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
        binding.startChatButton.setOnClickListener { openChat(Persona.KITTY) }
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
        binding.navChat.setOnClickListener { openChat(Persona.KITTY) }
        binding.navModels.setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
        }
        binding.navMore.setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }
        binding.centerFab.setOnClickListener { openChat(Persona.KITTY) }
    }

    /**
     * If the previous run crashed (Java crash saved, or a leftover native
     * breadcrumb), show the report once with Copy/Share so the user can send
     * it. A model that killed the process is blocked automatically.
     */
    private fun showCrashReportIfAny() {
        val report = CrashLogger.pendingReport(this) ?: return
        // Block the model that was loading/running when the process died.
        CrashLogger.breadcrumbModelId(this)?.let {
            CrashLogger.blockModel(this, it, "process died during this model")
        }
        val short = if (report.length > 1600) report.take(1600) + "\n…" else report
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Alpha AI قفل لوحده المرة اللي فاتت")
            .setMessage(
                "التطبيق اتقفل بشكل غير متوقع آخر مرة. لو فيه نموذج تسبب في كده " +
                    "اتمنع تلقائيًا عشان ميكراشش تاني. ابعت التقرير ده لدعم ألفا لو " +
                    "المشكلة اتكررت:\n\n$short"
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
