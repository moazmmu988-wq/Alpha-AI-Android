package com.alphaai.assistant

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.alphaai.assistant.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Characters carousel
        binding.charactersRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.charactersRecycler.adapter =
            CharactersAdapter(Persona.values().toList()) { persona ->
                openChat(persona)
            }

        // Hero buttons
        binding.startChatButton.setOnClickListener { openChat(Persona.ALPHA) }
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
        binding.navChat.setOnClickListener { openChat(Persona.ALPHA) }
        binding.navModels.setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
        }
        binding.navMore.setOnClickListener {
            startActivity(Intent(this, MoreActivity::class.java))
        }
        binding.centerFab.setOnClickListener { openChat(Persona.ALPHA) }
    }

    private fun openChat(persona: Persona) {
        val intent = Intent(this, ChatActivity::class.java)
            .putExtra(ChatActivity.EXTRA_PERSONA, persona.name)
        startActivity(intent)
    }
}
