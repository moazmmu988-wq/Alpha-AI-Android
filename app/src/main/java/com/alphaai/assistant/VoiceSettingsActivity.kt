package com.alphaai.assistant

import android.content.Intent
import android.os.Bundle
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.alphaai.assistant.databinding.ActivityVoiceSettingsBinding

/** Every listening and speaking setting in one place, saved as it changes. */
class VoiceSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceSettingsBinding
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)
        VoiceManager.init(this)

        binding.handsFreeSwitch.isChecked = prefs.handsFreeEnabled
        binding.handsFreeSwitch.setOnCheckedChangeListener { _, on ->
            prefs.handsFreeEnabled = on
        }

        binding.wakeWordSwitch.isChecked = prefs.wakeWordEnabled
        binding.wakeWordSwitch.setOnCheckedChangeListener { _, on ->
            prefs.wakeWordEnabled = on
        }

        binding.wakeWordEdit.setText(prefs.wakeWord)
        binding.wakeWordEdit.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveWakeWord()
        }

        // Silence: 500 ms to 4000 ms, in 100 ms steps
        binding.silenceSeek.max = 35
        binding.silenceSeek.progress = ((prefs.voiceSilenceMs - 500) / 100).coerceIn(0, 35)
        showSilence(prefs.voiceSilenceMs)
        binding.silenceSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                val ms = 500 + value * 100
                showSilence(ms)
                if (fromUser) prefs.voiceSilenceMs = ms
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        // Speed and pitch: 0.5x to 2.0x in 0.1 steps
        binding.speedSeek.max = 15
        binding.speedSeek.progress = ((prefs.voiceSpeed - 0.5f) * 10f).toInt().coerceIn(0, 15)
        showFactor(binding.speedLabel, "سرعة الكلام", prefs.voiceSpeed)
        binding.speedSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                val factor = 0.5f + value * 0.1f
                showFactor(binding.speedLabel, "سرعة الكلام", factor)
                if (fromUser) prefs.voiceSpeed = factor
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        binding.pitchSeek.max = 15
        binding.pitchSeek.progress = ((prefs.voicePitch - 0.5f) * 10f).toInt().coerceIn(0, 15)
        showFactor(binding.pitchLabel, "درجة الصوت", prefs.voicePitch)
        binding.pitchSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                val factor = 0.5f + value * 0.1f
                showFactor(binding.pitchLabel, "درجة الصوت", factor)
                if (fromUser) prefs.voicePitch = factor
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })

        binding.cloudSwitch.isChecked = prefs.cloudVoiceEnabled
        binding.cloudSwitch.setOnCheckedChangeListener { _, on -> prefs.cloudVoiceEnabled = on }

        binding.neuralSwitch.isChecked = prefs.neuralVoiceEnabled
        binding.neuralSwitch.setOnCheckedChangeListener { _, on -> prefs.neuralVoiceEnabled = on }

        binding.hapticsSwitch.isChecked = prefs.voiceHaptics
        binding.hapticsSwitch.setOnCheckedChangeListener { _, on -> prefs.voiceHaptics = on }

        binding.duckSwitch.isChecked = prefs.duckOthers
        binding.duckSwitch.setOnCheckedChangeListener { _, on -> prefs.duckOthers = on }

        binding.autoLangSwitch.isChecked = prefs.autoLanguage
        binding.autoLangSwitch.setOnCheckedChangeListener { _, on -> prefs.autoLanguage = on }

        binding.partialsSwitch.isChecked = prefs.showPartials
        binding.partialsSwitch.setOnCheckedChangeListener { _, on -> prefs.showPartials = on }

        binding.echoSwitch.isChecked = prefs.echoGuard
        binding.echoSwitch.setOnCheckedChangeListener { _, on -> prefs.echoGuard = on }

        binding.bluetoothSwitch.isChecked = prefs.voiceBluetooth
        binding.bluetoothSwitch.setOnCheckedChangeListener { _, on -> prefs.voiceBluetooth = on }

        binding.bubbleBootSwitch.isChecked = prefs.bubbleOnBoot
        binding.bubbleBootSwitch.setOnCheckedChangeListener { _, on -> prefs.bubbleOnBoot = on }

        binding.bubbleSwitch.isChecked = prefs.bubbleEnabled
        binding.bubbleSwitch.setOnCheckedChangeListener { _, on -> setBubble(on) }

        binding.pickVoiceButton.setOnClickListener { pickVoice() }

        binding.testVoiceButton.setOnClickListener { testSpeak() }

        binding.historyButton.setOnClickListener {
            startActivity(Intent(this, VoiceHistoryActivity::class.java))
        }

        binding.closeButton.setOnClickListener { finish() }
    }

    private fun saveWakeWord() {
        val text = binding.wakeWordEdit.text?.toString()?.trim().orEmpty()
        prefs.wakeWord = text.ifBlank { "يا كيتي" }
    }

    private fun showSilence(ms: Int) {
        val secs = String.format(java.util.Locale.US, "%.1f", ms / 1000f)
        binding.silenceLabel.text = "مدة السكوت قبل ما يبعت: $secs ثانية"
    }

    private fun showFactor(label: android.widget.TextView, name: String, factor: Float) {
        label.text = name + ": " + String.format(java.util.Locale.US, "%.1f", factor) + "x"
    }

    /** Every voice the app can speak with: cloud first, then the phone's own. */
    private fun pickVoice() {
        val entries = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (prefs.cloudVoiceEnabled) {
            GeminiTts.VOICES.forEach { pair ->
                entries.add("Gemini · " + pair.second)
                actions.add {
                    prefs.cloudVoiceName = pair.first
                    prefs.cloudVoiceEnabled = true
                    testSpeak()
                }
            }
        }
        VoiceManager.androidVoiceNames(this).forEach { pair ->
            entries.add("الموبايل · " + pair.second)
            actions.add {
                prefs.selectedVoiceName = pair.first
                VoiceManager.manualVoiceName = pair.first
                prefs.cloudVoiceEnabled = false
                binding.cloudSwitch.isChecked = false
                testSpeak()
            }
        }
        if (entries.isEmpty()) {
            android.widget.Toast.makeText(
                this,
                "مفيش أصوات متاحة لسه. شغّل الصوت من السحابة أو استنى محرك الجهاز يحمّل.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("اختار الصوت")
            .setItems(entries.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton("تمام", null)
            .show()
    }

    /**
     * Turning the bubble on asks for "draw over other apps" once, with the
     * reason in plain Arabic; a refusal gets a button to the exact screen.
     */
    private fun setBubble(on: Boolean) {
        prefs.bubbleEnabled = on
        if (!on) {
            BubbleService.stop(this)
            return
        }
        if (android.provider.Settings.canDrawOverlays(this)) {
            BubbleService.start(this)
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("محتاجة إذن الظهور فوق التطبيقات")
            .setMessage(
                "عشان الأيقونة تفضل فوق أي تطبيق، أندرويد بيطلب منك تسمح بخيار " +
                    "\"الظهور فوق التطبيقات\". الإذن ده بيسمح للأيقونة تبان بس، " +
                    "ومش بيقرا اللي مكتوب على شاشتك."
            )
            .setPositiveButton("افتح الإعدادات") { _, _ ->
                runCatching {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                }
            }
            .setNegativeButton("مش دلوقتي") { _, _ ->
                binding.bubbleSwitch.isChecked = false
                prefs.bubbleEnabled = false
            }
            .show()
    }

    private fun testSpeak() {
        VoiceSession.focusForSpeech(this)
        VoiceManager.stop()
        VoiceManager.speak(
            this,
            "أهلاً يا معاذ، ده صوتي بعد التعديل. السرعة والدرجة بيتحفظوا على طول.",
            Persona.KITTY,
            prefs.voiceSpeed,
            prefs.voicePitch
        )
    }

    override fun onPause() {
        saveWakeWord()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // Coming back from the overlay permission screen
        if (prefs.bubbleEnabled) {
            if (android.provider.Settings.canDrawOverlays(this)) {
                binding.bubbleSwitch.isChecked = true
                BubbleService.start(this)
            } else {
                binding.bubbleSwitch.isChecked = false
                prefs.bubbleEnabled = false
                android.widget.Toast.makeText(
                    this,
                    "الإذن لسه مقفول، فالأيقونة مش هتظهر. تقدر تفتحه من إعدادات التطبيق.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
