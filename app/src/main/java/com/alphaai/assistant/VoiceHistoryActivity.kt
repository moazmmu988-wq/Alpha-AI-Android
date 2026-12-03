package com.alphaai.assistant

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.alphaai.assistant.databinding.ActivityVoiceHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What he said and what came back, replayable, with a retry per row. */
class VoiceHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceHistoryBinding
    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = Prefs(this)
        VoiceManager.init(this)
        binding.closeButton.setOnClickListener { finish() }
        binding.clearButton.setOnClickListener {
            VoiceSession.clearHistory(this)
            render()
        }
        render()
    }

    private fun render() {
        val list = binding.historyList
        list.removeAllViews()
        val rows = VoiceSession.history(this)
        if (rows.isEmpty()) {
            val empty = TextView(this)
            empty.text = "السجل فاضي. أول ما تكلمه هيتسجل هنا."
            empty.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            empty.textSize = 13f
            empty.setPadding(0, 12, 0, 12)
            list.addView(empty)
            return
        }
        val fmt = SimpleDateFormat("d MMM · HH:mm", Locale.US)
        rows.forEach { (transcript, reply, at) ->
            val card = LinearLayout(this)
            card.orientation = LinearLayout.VERTICAL
            card.setPadding(0, 10, 0, 10)

            val said = TextView(this)
            said.text = "🎤 $transcript"
            said.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            said.textSize = 14f
            card.addView(said)

            if (reply.isNotBlank()) {
                val answer = TextView(this)
                answer.text = "🤖 $reply"
                answer.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                answer.textSize = 13f
                answer.setPadding(0, 4, 0, 0)
                card.addView(answer)
            }

            val when_ = TextView(this)
            when_.text = if (at > 0) fmt.format(Date(at)) else ""
            when_.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            when_.textSize = 11f
            card.addView(when_)

            val actions = LinearLayout(this)
            actions.orientation = LinearLayout.HORIZONTAL
            actions.gravity = Gravity.START

            val replay = Button(this)
            replay.text = "اسمع تاني"
            replay.textSize = 12f
            replay.setOnClickListener {
                val spoken = reply.ifBlank { transcript }
                VoiceSession.focusForSpeech(this)
                VoiceManager.speak(
                    this, spoken, Persona.KITTY, prefs.voiceSpeed, prefs.voicePitch
                )
            }
            actions.addView(replay)

            val retry = Button(this)
            retry.text = "ابعتها تاني"
            retry.textSize = 12f
            retry.setOnClickListener {
                startActivity(
                    Intent(this, ChatActivity::class.java)
                        .putExtra("utterance", transcript)
                )
                finish()
            }
            actions.addView(retry)

            card.addView(actions)
            list.addView(card)
        }
    }
}
