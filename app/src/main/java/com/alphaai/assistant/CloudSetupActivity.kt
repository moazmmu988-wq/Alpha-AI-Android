package com.alphaai.assistant

import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.alphaai.assistant.databinding.ActivityCloudSetupBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "إعداد السحابة خطوة بخطوة": everything needed to go from no key to a working
 * cloud reply, inside the app, in Arabic, with the real test request in front
 * of the user instead of a silent save.
 *
 * The key is written straight into the encrypted store and never printed,
 * logged or put in a crash report.
 */
class CloudSetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCloudSetupBinding
    private lateinit var prefs: Prefs
    /** Fresh install: this screen is the only way into the app. */
    private var firstRun = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        firstRun = intent.getBooleanExtra(EXTRA_FIRST_RUN, false)
        // The gate: on a fresh install there is nothing behind this screen yet
        binding.backButton.visibility = if (firstRun) View.GONE else View.VISIBLE
        binding.backButton.setOnClickListener { finish() }
        if (firstRun) binding.saveKeyButton.text = "اختبر واحفظ وابدأ"

        val provider = CloudProviders.byId(prefs.cloudProvider)
        binding.providerName.text = provider.label
        binding.privacyText.text = provider.privacyNote
        binding.stepsText.text = steps(provider)

        binding.openStudioButton.setOnClickListener {
            if (provider.signupUrl.isNotBlank()) {
                runCatching {
                    startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(provider.signupUrl)
                        )
                    )
                }
            }
        }

        binding.fallbackSwitch.isChecked = prefs.allowLocalFallback
        binding.fallbackSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.allowLocalFallback = checked
        }

        binding.showKeyToggle.setOnClickListener {
            binding.keyInput.inputType = if (binding.keyInput.inputType ==
                (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            ) {
                binding.showKeyToggle.text = "اخفي"
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                binding.showKeyToggle.text = "اظهر"
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }

        binding.saveKeyButton.setOnClickListener { saveAndTest() }
        binding.guideButton.setOnClickListener {
            startActivity(android.content.Intent(this, GuideActivity::class.java))
        }

        // An existing key is never shown back - only whether one is stored
        binding.keyInput.hint = if (prefs.apiKey.isBlank()) "الصق المفتاح هنا"
        else "فيه مفتاح متسجل - الصق واحد جديد لو عايز تغيّره"
    }

    private fun steps(provider: CloudProvider): String = if (provider.id == CloudProviders.GEMINI) {
        """
        1. دوس "افتح AI Studio" تحت - هيفتح صفحة المفاتيح في المتصفح.
        2. سجّل دخول بحساب جوجل بتاعك.
        3. لو ظهرت شروط الاستخدام، اقبلها. AI Studio بيعمل لك مشروع ومفتاح تلقائي.
        4. دوس زرار "Create API key" (لو مفيش مفتاح جاهز).
        5. انسخ المفتاح زي ما هو - من غير مسافات.
        6. ارجع للتطبيق ده، الصقه في الخانة تحت، ودوس "اختبر واحفظ".
        """.trimIndent()
    } else if (provider.id == CloudProviders.OPENROUTER) {
        """
        1. دوس "افتح AI Studio" تحت - هيفتح صفحة مفاتيح OpenRouter.
        2. سجّل دخول (جوجل أو GitHub).
        3. دوس "Create Key" وسمّيه أي اسم.
        4. انسخ المفتاح اللي هيظهر (بيظهر مرة واحدة بس).
        5. ارجع هنا، الصقه في الخانة تحت، ودوس "اختبر واحفظ".
        6. بعد الحفظ دوس "اختار الموديل" في تاب More واختار موديل ":free".
        """.trimIndent()
    } else {
        """
        1. هات المفتاح من المزوّد اللي انت مختاره.
        2. حط عنوان الـAPI في تاب More (لازم يكون OpenAI-compatible).
        3. الصق المفتاح في الخانة تحت ودوس "اختبر واحفظ".
        """.trimIndent()
    }

    /**
     * Saves the key into the encrypted store, then makes one real request so
     * the user sees "it works" or the exact reason it does not - in Arabic.
     */
    private fun saveAndTest() {
        val typed = binding.keyInput.text?.toString()?.trim().orEmpty()
        if (typed.isNotBlank()) prefs.apiKey = typed
        binding.keyInput.setText("")
        val hasKey = prefs.apiKey.isNotBlank()
        if (!hasKey) {
            show("الصق المفتاح الأول وبعدين دوس اختبر واحفظ", error = true)
            return
        }
        // A saved key means he wants the cloud
        prefs.preferLocal = false
        binding.saveKeyButton.isEnabled = false
        binding.resultText.visibility = View.VISIBLE
        binding.resultText.text = "بختبر المفتاح بطلب حقيقي…"
        binding.testProgress.visibility = View.VISIBLE

        lifecycleScope.launch {
            // First run: start from the lightest model the provider lists, so a
            // heavy default name is not what greets new people.
            // Discover what this key can actually use, then start from the
            // lightest model in that list. Never a name the provider did not
            // give us - that is what kept answering 503.
            binding.resultText.visibility = View.VISIBLE
            binding.resultText.text = "بجهز الموديل…"
            val setupClient = AiClient(prefs)
            val ids = runCatching { setupClient.discoveredModels(force = true) }
                .getOrDefault(emptyList())
            if (ids.isNotEmpty() && (prefs.cloudModel.isBlank() || prefs.cloudModel !in ids)) {
                prefs.cloudModel = ids.first()
            }
            var res = withTimeoutOrNull(60_000) {
                withContext(Dispatchers.IO) {
                    AiClient(prefs).chatDetailed(
                        listOf(AiClient.ChatTurn("user", "قول OK وبس")),
                        "You are a connection test. Answer with one word."
                    )
                }
            }
            // A wrong model name is a setup problem, not a key problem: pick
            // one the provider actually lists and try once more.
            if (res is AiClient.Result.Failed && res.kind == AiClient.KIND_MODEL) {
                binding.resultText.text = "بختبر موديل تاني من القائمة…"
                res = withTimeoutOrNull(60_000) { recoverModel() } ?: res
            }
            binding.testProgress.visibility = View.GONE
            binding.saveKeyButton.isEnabled = true
            when (res) {
                null -> show("مفيش رد في 60 ثانية. اتأكد من النت وجرب تاني.", error = true)
                is AiClient.Result.Ok -> {
                    show(
                        "تمام ✅ المفتاح شغال.\n" +
                            "الموديل: ${prefs.effectiveCloudModel()}\n" +
                            "رد التجربة: ${res.text.take(120)}",
                        error = false
                    )
                    binding.keyInput.hint = "فيه مفتاح متسجل - الصق واحد جديد لو عايز تغيّره"
                    if (firstRun) openApp()
                }
                is AiClient.Result.NoKey -> show("مفيش مفتاح متسجل.", error = true)
                is AiClient.Result.BadKey -> show(
                    "المفتاح غلط أو مش مقروء ❌\n" +
                        "اتأكد إنك نسخته كامل من AI Studio، من غير مسافات. " +
                        "لو لسه مش شغال، اعمل مفتاح جديد من نفس الصفحة.",
                    error = true
                )
                is AiClient.Result.RateLimited -> {
                    // The key is fine - the shared free quota is spent. The
                    // person still gets in; the app works again shortly.
                    show(
                        "المفتاح صح ✅ بس الحصة المجانية خلصت النهاردة ⏳\n" +
                            "الحد اليومي خلص، وهيرجع لوحده بعد شوية أو بكرة الصبح.",
                        error = false
                    )
                    if (firstRun) openApp()
                }
                is AiClient.Result.Failed -> show(failureText(res), error = true)
            }
        }
    }

    /**
     * One explanation per failure, in Arabic, never the provider's JSON.
     * He saw a wall of braces on this screen; that must not happen again.
     */
    private fun failureText(res: AiClient.Result.Failed): String = AiClient(prefs).failureLine(res)

    /** 404 / "model not found": the configured model name does not exist. */
    private fun looksLikeModelError(detail: String): Boolean {
        val d = detail.lowercase()
        return d.startsWith("404") || d.contains("not found") || d.contains("not_found") ||
            (d.contains("model") && (d.contains("404") || d.contains("invalid")))
    }

    /** Asks the provider for its live list and retries with a real model. */
    private suspend fun recoverModel(): AiClient.Result? = withContext(Dispatchers.IO) {
        val client = AiClient(prefs)
        val models = client.listModels()
        val pick = models.firstOrNull { it.contains("flash", true) }
            ?: models.firstOrNull()
            ?: return@withContext null
        prefs.cloudModel = pick
        client.chatDetailed(
            listOf(AiClient.ChatTurn("user", "قول OK وبس")),
            "You are a connection test. Answer with one word."
        )
    }

    /** No internet looks like an exception name in the detail string. */
    private fun isNetworkError(detail: String): Boolean {
        val d = detail.lowercase()
        return listOf(
            "unknownhost", "unable to resolve", "timeout", "connect", "network", "ssl", "offline"
        ).any { d.contains(it) }
    }

    /** First run: this screen is the only door into the app. */
    private fun openApp() {
        startActivity(
            android.content.Intent(this, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
        finish()
    }

    companion object {
        const val EXTRA_FIRST_RUN = "first_run"
    }

    private fun show(message: String, error: Boolean) {
        binding.resultText.visibility = View.VISIBLE
        binding.resultText.text = message
        binding.resultText.setTextColor(
            androidx.core.content.ContextCompat.getColor(
                this,
                if (error) android.R.color.holo_red_dark else android.R.color.holo_green_dark
            )
        )
    }
}
