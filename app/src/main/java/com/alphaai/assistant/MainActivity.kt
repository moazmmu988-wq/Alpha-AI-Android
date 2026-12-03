package com.alphaai.assistant

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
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

        // Ask for every permission once, on first launch
        if (!prefs.permissionsAsked) {
            prefs.permissionsAsked = true
            allPermissionsLauncher.launch(
                arrayOf(
                    Manifest.permission.RECORD_AUDIO,
                    Manifest.permission.READ_CONTACTS,
                    Manifest.permission.CAMERA
                )
            )
        }

        val deviceTier = ModelCatalog.tierForRam(deviceRamBytes())
        val labelFor: (Persona) -> String = { persona ->
            val name = ModelCatalog.displayName(persona, deviceTier)
            "$name · ${ModelCatalog.formatSize(deviceTier.totalBytes)} · ${deviceTier.ramLabel}"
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
