package com.alphaai.assistant

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alphaai.assistant.databinding.ActivityModelsBinding
import kotlinx.coroutines.launch

/**
 * On-device model gallery: every character x every RAM tier, with real
 * downloads from Hugging Face, progress, recommended badge and delete.
 */
class ModelsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityModelsBinding
    private lateinit var modelManager: ModelManager
    private lateinit var adapter: ModelRowsAdapter
    private var deviceTier: ModelCatalog.Tier? = null
    private var activeDownload: String? = null

    data class Row(
        val persona: Persona,
        val tier: ModelCatalog.Tier
    ) {
        val key: String get() = "${persona.name}_${tier.id}"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityModelsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        modelManager = ModelManager(this, Prefs(this))
        deviceTier = ModelCatalog.tierForRam(deviceRamBytes())

        binding.backButton.setOnClickListener { finish() }

        val rows = mutableListOf<Row>()
        Persona.values().forEach { persona ->
            ModelCatalog.tiersFor(persona).forEach { tier ->
                rows.add(Row(persona, tier))
            }
        }

        adapter = ModelRowsAdapter(rows)
        binding.modelsRecycler.layoutManager = LinearLayoutManager(this)
        binding.modelsRecycler.adapter = adapter
        refreshStorage()
    }

    override fun onResume() {
        super.onResume()
        refreshStorage()
        adapter.notifyDataSetChanged()
    }

    private fun refreshStorage() {
        val used = modelManager.modelsStorageUsed()
        binding.storageText.text =
            "On-device models use ${ModelCatalog.formatSize(used)} of storage. " +
                "This phone has ${ModelCatalog.formatSize(deviceRamBytes())} RAM - " +
                "recommended: ${deviceTier?.paramsLabel ?: ""} models."
    }

    private fun deviceRamBytes(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    private fun startDownload(row: Row, position: Int) {
        if (activeDownload != null) {
            Toast.makeText(this, "One download at a time", Toast.LENGTH_SHORT).show()
            return
        }
        activeDownload = row.key
        adapter.notifyItemChanged(position)
        val holder =
            binding.modelsRecycler.findViewHolderForAdapterPosition(position) as? ModelRowsAdapter.VH

        lifecycleScope.launch {
            try {
                modelManager.download(row.persona, row.tier) { done, total ->
                    runOnUiThread {
                        holder?.progress?.visibility = View.VISIBLE
                        holder?.progress?.progress = ((done * 1000L) / total).toInt()
                        holder?.description?.text =
                            "${ModelCatalog.formatSize(done)} / ${ModelCatalog.formatSize(total)}"
                    }
                }
                runOnUiThread {
                    Toast.makeText(
                        this@ModelsActivity,
                        "${ModelCatalog.displayName(row.persona, row.tier)} downloaded ✓",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    AlertDialog.Builder(this@ModelsActivity)
                        .setTitle("Download failed")
                        .setMessage(
                            "Could not download the model (${e.javaClass.simpleName}).\n" +
                                "Check your internet connection and free storage, then try again."
                        )
                        .setPositiveButton("OK", null)
                        .show()
                }
            } finally {
                activeDownload = null
                runOnUiThread {
                    adapter.notifyItemChanged(position)
                    refreshStorage()
                }
            }
        }
    }

    private fun confirmDelete(row: Row, position: Int) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${ModelCatalog.displayName(row.persona, row.tier)}?")
            .setMessage("This frees ${ModelCatalog.formatSize(row.tier.totalBytes)} of storage. You can download it again anytime.")
            .setPositiveButton("Delete") { _, _ ->
                modelManager.deleteModel(row.persona, row.tier)
                adapter.notifyItemChanged(position)
                refreshStorage()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    inner class ModelRowsAdapter(private val rows: List<Row>) :
        RecyclerView.Adapter<ModelRowsAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.modelName)
            val size: TextView = view.findViewById(R.id.modelSize)
            val badge: TextView = view.findViewById(R.id.modelBadge)
            val description: TextView = view.findViewById(R.id.modelDescription)
            val progress: ProgressBar = view.findViewById(R.id.modelProgress)
            val button: Button = view.findViewById(R.id.modelButton)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_model, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            holder.name.text =
                "${row.persona.displayName} · ${ModelCatalog.displayName(row.persona, row.tier)}"
            holder.size.text = ModelCatalog.formatSize(row.tier.totalBytes)
            holder.badge.visibility =
                if (row.tier.id == deviceTier?.id) View.VISIBLE else View.GONE

            val downloaded = modelManager.isDownloaded(row.persona, row.tier)
            val downloading = activeDownload == row.key

            when {
                downloading -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.description.text =
                        "Downloading ${row.tier.paramsLabel} · ${row.tier.ramLabel}…"
                    holder.button.text = "Downloading…"
                    holder.button.isEnabled = false
                }
                downloaded -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = 1000
                    holder.description.text =
                        "Downloaded ✓ ${row.tier.paramsLabel} · recommended for ${row.tier.ramLabel}"
                    holder.button.text = "Delete"
                    holder.button.isEnabled = true
                }
                else -> {
                    holder.progress.visibility = View.GONE
                    holder.description.text =
                        "${row.tier.paramsLabel} tier · for ${row.tier.ramLabel} · " +
                            if (row.persona == Persona.ALPHA) "code expert model"
                            else "general chat model"
                    holder.button.text = "Download"
                    holder.button.isEnabled = activeDownload == null
                }
            }

            holder.button.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (modelManager.isDownloaded(row.persona, row.tier)) {
                    confirmDelete(row, pos)
                } else {
                    startDownload(row, pos)
                }
            }
        }
    }
}
