package com.alphaai.assistant

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityKeyGuideBinding

/**
 * "كيف أجيب المفتاح": the four real screenshots of the Gemini key flow, one
 * short Arabic line each, in the order the person actually sees them.
 *
 * The images are the ones the user took on his own phone, cropped to the part
 * that matters - the blue circles are the whole point, so they are kept.
 */
class GuideActivity : AppCompatActivity() {

    private lateinit var binding: ActivityKeyGuideBinding

    private val steps: List<Pair<Int, String>> = listOf(
        R.drawable.keyguide_1 to
            "١. افتح صفحة المفاتيح من aistudio.google.com/apikey، ودوس على " +
            "«Create API key» اللي جوّه الدايرة الزرقاء.",
        R.drawable.keyguide_2 to
            "٢. اكتب اسم للمفتاح زي ما انت عايز (أي اسم)، وبعدين افتح قائمة " +
            "المشاريع ودوس «Import project».",
        R.drawable.keyguide_3 to
            "٣. علّم على المشروع بتاعك من القائمة (اللي عليه Free tier) ودوس استيراد. " +
            "لو مفيش مشاريع خالص، اعمل واحد جديد بنفس الشاشة.",
        R.drawable.keyguide_4 to
            "٤. أخيرًا دوس على أيقونة النسخ اللي جنب المفتاح (جوّه الدايرة)، " +
            "وارجع للتطبيق والصق المفتاح في الخانة تحت."
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityKeyGuideBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.backButton.setOnClickListener { finish() }
        binding.doneButton.setOnClickListener { finish() }

        val density = resources.displayMetrics.density
        steps.forEach { (res, caption) ->
            val image = android.widget.ImageView(this).apply {
                setImageResource(res)
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (14 * density).toInt() }
            }
            val text = android.widget.TextView(this).apply {
                this.text = caption
                textSize = 14f
                setPadding(0, (8 * density).toInt(), 0, 0)
                setTextColor(androidx.core.content.ContextCompat.getColor(
                    this@GuideActivity, R.color.text_secondary
                ))
            }
            binding.stepsContainer.addView(image)
            binding.stepsContainer.addView(text)
        }
    }
}
