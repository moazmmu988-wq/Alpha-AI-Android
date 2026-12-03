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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)

        binding.backButton.setOnClickListener { finish() }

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
            val res = withTimeoutOrNull(60_000) {
                withContext(Dispatchers.IO) {
                    AiClient(prefs).chatDetailed(
                        emptyList(), "Reply with the single word: OK"
                    )
                }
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
                }
                is AiClient.Result.NoKey -> show("مفيش مفتاح متسجل.", error = true)
                is AiClient.Result.BadKey -> show(
                    "المفتاح مرفوض (${res.detail}).\n" +
                        "اتأكد إنك نسخته كامل، وإنه من نفس الحساب اللي عملته بيه.",
                    error = true
                )
                is AiClient.Result.RateLimited -> show(
                    "المفتاح شغال، بس حد الطلبات المجانية خلص دلوقتي. " +
                        "بيرجع بعد شوية أو بكرة - الرد هييجي من الموبايل لحد ما يرجع.",
                    error = true
                )
                is AiClient.Result.Failed -> show(
                    "الطلب فشل: ${res.detail}\n" +
                        "لو الرقم 404 يبقى اسم الموديل مش موجود - اختار موديل من \"اختار الموديل\".",
                    error = true
                )
            }
        }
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
