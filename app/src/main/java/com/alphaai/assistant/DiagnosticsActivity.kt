package com.alphaai.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.alphaai.assistant.databinding.ActivityDiagnosticsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * "افحص التطبيق": a live self-test that runs on the phone and prints a
 * PASS / WARN / FAIL list with the reason for every failure, so a broken
 * feature is reported as data instead of "حاجات كتير مش شغالة".
 *
 * Everything here is a real check against the device, not a static claim:
 * services are queried, the mic is opened, the model is loaded and asked a
 * short question, the network is dialled. Nothing secret is printed: the
 * shared report never contains the API key.
 */
class DiagnosticsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDiagnosticsBinding
    private lateinit var prefs: Prefs
    private lateinit var modelManager: ModelManager

    private val rows = mutableListOf<Check>()
    private var running = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            // Re-run so the list reflects what was just granted
            startAudit()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDiagnosticsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)
        modelManager = ModelManager(this, prefs)

        binding.backButton.setOnClickListener { finish() }
        binding.btnRerun.setOnClickListener { startAudit() }
        binding.btnShare.setOnClickListener { shareReport() }

        startAudit()
    }

    // ---------- check model ----------

    private data class Check(
        val name: String,
        val status: Int,
        val detail: String,
        val fixLabel: String? = null,
        val fix: (() -> Unit)? = null
    )

    private fun startAudit() {
        if (running) return
        running = true
        binding.checkList.removeAllViews()
        rows.clear()
        binding.diagSummary.text = "بفحص الجهاز…"
        binding.diagProgress.visibility = View.VISIBLE

        lifecycleScope.launch {
            add(deviceInfo())
            add(accessibilityCheck())
            add(notificationCheck())
            add(micCheck())
            add(speechRecognizerCheck())
            add(ttsCheck())
            add(foregroundServiceCheck())
            add(batteryOptimizationCheck())
            add(storageCheck())
            add(ramCheck())
            add(permissionCheck())
            add(keystoreCheck())
            add(memoryStoreCheck())
            add(crashLogCheck())
            val model = modelCheck()
            add(model)
            add(networkCheck())
            add(cloudCheck())
            // The heavy one last: it loads the model and generates tokens.
            if (model.status == PASS || model.status == WARN) add(inferenceCheck())
            finishAudit()
        }
    }

    private fun finishAudit() {
        running = false
        binding.diagProgress.visibility = View.GONE
        val ok = rows.count { it.status == PASS }
        val warn = rows.count { it.status == WARN }
        val bad = rows.count { it.status == FAIL }
        binding.diagSummary.text = when {
            bad > 0 -> "❌ $bad مش شغال · ⚠️ $warn تحذير · ✅ $ok تمام\n" +
                "دي الحاجات اللي محتاجة تصليح فوق."
            warn > 0 -> "⚠️ $warn تحذير · ✅ $ok تمام\nمفيش حاجة واقفة خالص."
            else -> "✅ كله تمام ($ok فحص نجح)"
        }
    }

    // ---------- individual checks ----------

    private fun deviceInfo(): Check {
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrDefault("?")
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        return Check(
            "الجهاز والتطبيق",
            INFO,
            "Alpha AI $version · ${Build.MANUFACTURER} ${Build.MODEL} · " +
                "أندرويد ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
                "النموذج الشغال: ${model?.displayName ?: "مفيش"}"
        )
    }

    private fun accessibilityCheck(): Check {
        val bound = AccessibilityController.isBound()
        val enabled = AccessibilityController.isEnabled(this)
        return when {
            bound -> Check("خدمة التحكم في الموبايل", PASS, "مفعّلة ومتصلة ✅")
            enabled -> Check(
                "خدمة التحكم في الموبايل", WARN,
                "مفعّلة في إعدادات الجهاز بس لسه مش متصلة بالتطبيق. " +
                    "اقفل التطبيق وافتحه تاني، ولو فضلت كده اقفل التفعيل وشغّله تاني.",
                "افتح الإعدادات"
            ) { openAccessibilitySettings() }
            else -> Check(
                "خدمة التحكم في الموبايل", FAIL,
                "مش مفعّلة - كل أوامر فتح التطبيقات والضغط والكتابة والرجوع " +
                    "والسكرين شوت مش هتشتغل من غيرها.",
                "فعّلها"
            ) { openAccessibilitySettings() }
        }
    }

    private fun notificationCheck(): Check {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return Check("إشعارات", PASS, "مش محتاجة إذن على النسخة دي من أندرويد")
        }
        val granted = granted(Manifest.permission.POST_NOTIFICATIONS)
        return if (granted) Check("إشعارات", PASS, "مسموحة ✅")
        else Check(
            "إشعارات", FAIL,
            "مرفوضة - مفيش إشعار أثناء التحميل أو التفكير، والخدمة اللي بتحمي " +
                "التوليد من القتل ممكن النظام يخفيها.",
            "اسمح"
        ) { permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
    }

    private suspend fun micCheck(): Check = withContext(Dispatchers.IO) {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            return@withContext Check(
                "الميكروفون", FAIL,
                "إذن التسجيل مرفوض - مفيش كلام ولا أوامر صوتية.",
                "اسمح"
            ) { permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
        }
        // A permission is not proof the mic works: open it for real.
        val opened = runCatching {
            val rate = 16000
            val min = AudioRecord.getMinBufferSize(
                rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC, rate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                if (min > 0) min * 2 else 4096
            )
            val ok = record.state == AudioRecord.STATE_INITIALIZED
            runCatching { record.release() }
            ok
        }.getOrDefault(false)
        if (opened) Check("الميكروفون", PASS, "الإذن موجود والمايك بيفتح فعلًا ✅")
        else Check(
            "الميكروفون", FAIL,
            "الإذن موجود بس المايك مش بيفتح - تطبيق تاني واخد المايك أو الجهاز رافضه."
        )
    }

    private fun speechRecognizerCheck(): Check {
        val available = runCatching { SpeechRecognizer.isRecognitionAvailable(this) }
            .getOrDefault(false)
        return if (available) Check(
            "التعرف على الكلام", PASS,
            "متاح على الجهاز · اللغة المختارة: ${prefs.voiceLanguage}"
        )
        else Check(
            "التعرف على الكلام", FAIL,
            "مفيش خدمة تعرف صوتي على الجهاز. نزّل \"Google\" أو \"Speech Services\" " +
                "وفعّل اللغة العربية، أو استخدم الكتابة.",
            "افتح الإعدادات"
        ) {
            runCatching {
                startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            }
        }
    }

    private suspend fun ttsCheck(): Check = withContext(Dispatchers.IO) {
        VoiceManager.init(this@DiagnosticsActivity)
        // The engine binds asynchronously; give it a moment before judging it.
        val deadline = System.currentTimeMillis() + 2500
        while (!VoiceManager.engineReady() && System.currentTimeMillis() < deadline) {
            Thread.sleep(100)
        }
        if (!VoiceManager.engineReady()) {
            return@withContext Check(
                "صوت الرد (TTS)", FAIL,
                "محرك الصوت مش راضي يشتغل. نزّل \"Speech Services by Google\" أو " +
                    "\"Samsung TTS\" من المتجر وفعّله من إعدادات الصوت.",
                "افتح الإعدادات"
            ) { openTtsSettings() }
        }
        val voice = VoiceManager.arabicVoiceName()
        if (voice != null) Check(
            "صوت الرد (TTS)", PASS, "محرك الصوت شغال · صوت عربي: $voice ✅"
        ) else Check(
            "صوت الرد (TTS)", WARN,
            "المحرك شغال بس مفيش صوت عربي متحمّل على الجهاز، فالرد العربي هيطلع " +
                "ساكت. نزّل Arabic من إعدادات محرك الصوت (Samsung TTS فيه عربي).",
            "افتح الإعدادات"
        ) { openTtsSettings() }
    }

    private suspend fun foregroundServiceCheck(): Check = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !granted(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            return@withContext Check(
                "خدمة الخلفية", WARN,
                "الإشعارات مرفوضة، والنظام ممكن يمنع أو يخفي خدمة الخلفية. " +
                    "اسمح بالإشعارات الأول.",
                "اسمح"
            ) { permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
        }
        val ctx = this@DiagnosticsActivity
        val started = runCatching {
            ContextCompat.startForegroundService(
                ctx, Intent(ctx, InferenceGuardService::class.java)
            )
            true
        }.getOrDefault(false)
        // Stop it again immediately: this was a liveness test, not a job.
        Thread.sleep(400)
        InferenceGuardService.stop(ctx)
        if (started) Check("خدمة الخلفية", PASS, "بتشتغل ✅ (دي اللي بتحمي التوليد من القتل)")
        else Check(
            "خدمة الخلفية", FAIL,
            "النظام رفض تشغيل الخدمة الأمامية - التوليد الطويل ممكن يتقتل."
        )
    }

    private fun batteryOptimizationCheck(): Check {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = runCatching {
            pm.isIgnoringBatteryOptimizations(packageName)
        }.getOrDefault(false)
        return if (ignoring) Check("تحسين البطارية", PASS, "التطبيق مستثنى ✅ الاستماع في الخلفية هيعيش")
        else Check(
            "تحسين البطارية", WARN,
            "التطبيق مش مستثنى - الوضع الخلفي ممكن يتوقف لما الشاشة تقفل.",
            "استثنِه"
        ) {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:$packageName"))
                )
            }.onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }
    }

    private fun storageCheck(): Check {
        val free = modelManager.freeBytes()
        return if (free > 1_500_000_000L) Check(
            "مساحة التخزين", PASS, "فاضي ${ModelCatalog.formatSize(free)} ✅"
        ) else Check(
            "مساحة التخزين", WARN,
            "فاضي ${ModelCatalog.formatSize(free)} بس - مش كفاية لموديل 1.5B " +
                "(محتاج ~1 جيجا).",
            "افتح الموديلات"
        ) { startActivity(Intent(this, ModelsActivity::class.java)) }
    }

    private fun ramCheck(): Check {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val total = ModelCatalog.formatSize(info.totalMem)
        val avail = ModelCatalog.formatSize(info.availMem)
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
        val heavy = model != null && model.id != "m0"
        return if (avail.isNotEmpty() && info.availMem > 900_000_000L) Check(
            "الرام", PASS, "فاضي $avail من $total ✅"
        ) else Check(
            "الرام", if (heavy) WARN else PASS,
            "فاضي $avail من $total" +
                if (heavy) " - الموديل الحالي ممكن يبقى تقيل، شغّل وضع التوفير من الإعدادات." else ""
        )
    }

    private fun permissionCheck(): Check {
        val missing = runtimePermissions().filterNot { granted(it) }
        if (missing.isEmpty()) return Check("صلاحيات الموبايل", PASS, "كل الصلاحيات ممنوحة ✅")
        val names = missing.map { shortName(it) }.joinToString("، ")
        return Check(
            "صلاحيات الموبايل", FAIL,
            "ناقص ${missing.size}: $names\n" +
                "الأوامر اللي بتستخدمهم (اتصال، رسايل، كاميرا، كونتاكتس، كالندر، موقع) " +
                "هتفشل من غيرهم.",
            "اسمح بالكل"
        ) { permissionLauncher.launch(missing.toTypedArray()) }
    }

    private fun keystoreCheck(): Check {
        val probe = "alpha-selftest-${System.currentTimeMillis()}"
        val enc = SecretStore.encrypt(probe)
        val dec = enc?.let { SecretStore.decrypt(it) }
        return if (dec == probe) Check(
            "تشفير المفتاح", PASS, "Android Keystore شغال ✅ (مفتاح الـAPI متشفر)"
        ) else Check(
            "تشفير المفتاح", FAIL,
            "تشفير المفتاح فشل - مفتاح الـAPI مش هيتحفظ صح على الجهاز ده."
        )
    }

    private fun memoryStoreCheck(): Check {
        val facts = prefs.memories().size
        val favs = prefs.favorites().size
        val digest = prefs.digest(prefs.defaultPersona).lines().count { it.isNotBlank() }
        return Check(
            "الذاكرة المحلية", PASS,
            "$facts معلومة عنك · $favs رد مفضل · $digest سطر ملخص للمحادثة"
        )
    }

    private fun crashLogCheck(): Check {
        val report = CrashLogger.pendingReport(this)
        return if (report == null) Check("سجل الأعطال", PASS, "مفيش عطل مسجل ✅")
        else Check(
            "سجل الأعطال", WARN,
            "فيه عطل مسجل من آخر مرة. ابعته من تاب \"More\" > Crash report.",
            "اعرضه"
        ) {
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
    }

    private fun modelCheck(): Check {
        val active = modelManager.activeModel()
        val any = active ?: modelManager.anyDownloadedModel()
        if (any == null) {
            return Check(
                "الموديل المحلي", FAIL,
                "مفيش موديل متحمّل - الرد هيعتمد على الـAPI أو مش هيشتغل خالص.",
                "نزّل موديل"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
        }
        val file = modelManager.modelFile(any.id)
        val exists = file.exists()
        val sizeOk = exists && file.length() == any.totalBytes
        val healthy = modelManager.isModelHealthy(any.id)
        val blocked = CrashLogger.blockedModels(this).contains(any.id)
        return when {
            !exists -> Check(
                "الموديل المحلي", FAIL,
                "${any.displayName}: الملف مش موجود على الجهاز (اتمسح أو التحميل مكملش).",
                "افتح الموديلات"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
            !sizeOk -> Check(
                "الموديل المحلي", FAIL,
                "${any.displayName}: حجم الملف ${ModelCatalog.formatSize(file.length())} " +
                    "بدل ${ModelCatalog.formatSize(any.totalBytes)} - التحميل ناقص.",
                "افتح الموديلات"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
            !healthy -> Check(
                "الموديل المحلي", FAIL,
                "${any.displayName}: الملف تالف (مش GGUF سليم). امسحه ونزّله تاني.",
                "افتح الموديلات"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
            blocked -> Check(
                "الموديل المحلي", WARN,
                "${any.displayName}: موجود وسليم بس متوقف بعد أعطال متكررة. " +
                    "شيله من الإيقاف من تاب More.",
                "افتح الموديلات"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
            active == null -> Check(
                "الموديل المحلي", WARN,
                "${any.displayName} متحمّل بس مش متحدد كنشط.",
                "اختاره"
            ) { startActivity(Intent(this, ModelsActivity::class.java)) }
            else -> Check(
                "الموديل المحلي", PASS,
                "${any.displayName} ${any.quant} · ${ModelCatalog.formatSize(file.length())} · " +
                    "سليم ✅ · context ${any.contextSize}"
            )
        }
    }

    private suspend fun networkCheck(): Check = withContext(Dispatchers.IO) {
        val reachable = runCatching {
            val conn = URL("https://clients3.google.com/generate_204")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399
        }.getOrDefault(false)
        if (reachable) Check(
            "الإنترنت", PASS,
            "متصل ✅ · الـAPI والتحميل والتحديثات شغالين"
        ) else Check(
            "الإنترنت", WARN,
            "مفيش اتصال دلوقتي - الرد المحلي شغال عادي، لكن التحميل " +
                "والـAPI والتحديثات لأ."
        )
    }

    /**
     * A real request to the configured cloud provider: the only way to know
     * the key, the model name and the quota all still work.
     */
    private suspend fun cloudCheck(): Check = withContext(Dispatchers.IO) {
        val provider = CloudProviders.byId(prefs.cloudProvider)
        if (prefs.apiKey.isBlank()) {
            return@withContext Check(
                "السحابة (${provider.label})", WARN,
                "مفيش مفتاح متسجل. اعمل واحد مجاني من ${provider.signupUrl} " +
                    "وحطه في تاب More > المزوّد. الرد دلوقتي من على الجهاز بس.",
                "افتح More"
            ) { startActivity(Intent(this@DiagnosticsActivity, MoreActivity::class.java)) }
        }
        if (prefs.chatLocalOnly) {
            return@withContext Check(
                "السحابة (${provider.label})", WARN,
                "المفتاح متسجل بس انت قافل السحابة (\"خليها على الجهاز بس\"). " +
                    "كل الردود من الموبايل.",
                "افتح More"
            ) { startActivity(Intent(this@DiagnosticsActivity, MoreActivity::class.java)) }
        }
        val started = System.currentTimeMillis()
        val res = withTimeoutOrNull(45_000) {
            AiClient(prefs).chatDetailed(
                emptyList(), "Reply with the single word: OK"
            )
        }
        val secs = (System.currentTimeMillis() - started) / 1000
        when (res) {
            null -> Check("السحابة (${provider.label})", FAIL, "مردش في 45 ثانية.")
            is AiClient.Result.Ok -> Check(
                "السحابة (${provider.label})", PASS,
                "شغالة · ${prefs.effectiveCloudModel()} · رد في ${secs}ث ✅"
            )
            is AiClient.Result.NoKey -> Check("السحابة (${provider.label})", WARN, "مفيش مفتاح")
            is AiClient.Result.BadKey -> Check(
                "السحابة (${provider.label})", FAIL,
                "${res.detail} - الرد هيرجع من على الجهاز لحد ما تحط مفتاح صح."
            )
            is AiClient.Result.RateLimited -> Check(
                "السحابة (${provider.label})", WARN,
                "حد الطلبات المجانية خلص دلوقتي. بيرجع بعد شوية، والرد من الجهاز في الوقت ده."
            )
            is AiClient.Result.Failed -> Check(
                "السحابة (${provider.label})", FAIL,
                "الطلب فشل: ${res.detail}"
            )
        }
    }

    private suspend fun inferenceCheck(): Check = withContext(Dispatchers.IO) {
        val model = modelManager.activeModel() ?: modelManager.anyDownloadedModel()
            ?: return@withContext Check("تشغيل النموذج", FAIL, "مفيش موديل")
        val persona = runCatching { Persona.valueOf(prefs.defaultPersona) }
            .getOrDefault(Persona.ALPHA)
        val started = System.currentTimeMillis()
        val reply = withTimeoutOrNull(180_000) {
            runCatching {
                AlphaEngine.chat(
                    this@DiagnosticsActivity, modelManager, model,
                    emptyList(), "قول أهلاً في كلمة واحدة", persona, prefs
                )
            }.getOrNull()
        }
        val secs = (System.currentTimeMillis() - started) / 1000
        when {
            reply == null -> Check(
                "تشغيل النموذج", FAIL,
                "الموديل مش بيرد (عدّى 3 دقايق أو حصل خطأ). جرّب موديل أصغر " +
                    "أو شوف سجل الأعطال."
            )
            reply.spokenText.isBlank() -> Check(
                "تشغيل النموذج", FAIL, "الموديل رد برد فاضي بعد ${secs}ث."
            )
            else -> Check(
                "تشغيل النموذج", PASS,
                "رد في ${secs}ث · ${String.format(Locale.US, "%.1f", reply.tokensPerSecond)} tok/s\n" +
                    "الرد: ${reply.spokenText.take(80)}"
            )
        }
    }

    // ---------- helpers ----------

    private fun add(check: Check) {
        rows += check
        render(check)
    }

    private fun render(check: Check) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(30, 24, 30, 24)
            background = ContextCompat.getDrawable(this@DiagnosticsActivity, R.drawable.bg_card_glass)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = 10
            }
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(this).apply {
            text = symbol(check.status)
            textSize = 16f
        })
        head.addView(TextView(this).apply {
            text = check.name
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 10 }
        })
        if (check.fix != null && check.fixLabel != null) {
            head.addView(Button(this).apply {
                text = check.fixLabel
                textSize = 12f
                isAllCaps = false
                setOnClickListener { check.fix?.invoke() }
            })
        }
        row.addView(head)
        row.addView(TextView(this).apply {
            text = check.detail
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@DiagnosticsActivity, R.color.text_secondary))
            setPadding(0, 8, 0, 0)
        })
        binding.checkList.addView(row)
        val scroll = binding.checkList.parent as? android.widget.ScrollView
        scroll?.post { runCatching { scroll.fullScroll(View.FOCUS_DOWN) } }
    }

    private fun symbol(status: Int): String = when (status) {
        PASS -> "✅"
        WARN -> "⚠️"
        FAIL -> "❌"
        else -> "ℹ️"
    }

    private fun shareReport() {
        val sb = StringBuilder()
        sb.appendLine("Alpha AI self-test")
        sb.appendLine("----------")
        rows.forEach { c ->
            val tag = when (c.status) {
                PASS -> "PASS"
                WARN -> "WARN"
                FAIL -> "FAIL"
                else -> "INFO"
            }
            sb.appendLine("[$tag] ${c.name}")
            c.detail.lineSequence().forEach { sb.appendLine("    $it") }
        }
        runCatching {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Alpha AI self-test report")
                        putExtra(Intent.EXTRA_TEXT, sb.toString())
                    }, "ابعت تقرير الفحص"
                )
            )
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun runtimePermissions(): List<String> {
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
        return perms
    }

    private fun shortName(permission: String): String = when (permission) {
        Manifest.permission.RECORD_AUDIO -> "المايك"
        Manifest.permission.CAMERA -> "الكاميرا"
        Manifest.permission.READ_CONTACTS -> "جهات الاتصال"
        Manifest.permission.CALL_PHONE -> "الاتصال"
        Manifest.permission.SEND_SMS -> "الرسايل"
        Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR -> "الكالندر"
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION -> "الموقع"
        Manifest.permission.BLUETOOTH_CONNECT -> "البلوتوث"
        Manifest.permission.POST_NOTIFICATIONS -> "الإشعارات"
        else -> "صور/فيديو/صوت"
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private fun openTtsSettings() {
        runCatching {
            startActivity(Intent("com.android.settings.TTS_SETTINGS"))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    private companion object {
        const val PASS = 0
        const val WARN = 1
        const val FAIL = 2
        const val INFO = 3
    }
}
