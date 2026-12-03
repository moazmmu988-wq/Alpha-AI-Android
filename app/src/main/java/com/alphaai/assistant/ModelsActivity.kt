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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alphaai.assistant.databinding.ActivityModelsBinding
import kotlinx.coroutines.launch

/**
 * The Models tab: exactly 4 on-device chat models to pick from (the chosen
 * one works with every character), plus the optional HD neural Arabic voice.
 * Downloads run in a foreground service, so leaving this screen does not
 * stop them.
 */
class ModelsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityModelsBinding
    private lateinit var prefs: Prefs
    private lateinit var modelManager: ModelManager
    private lateinit var adapter: RowsAdapter
    private var recommendedId: String = "m0"
    private var lastBusState: DownloadBus.State? = null

    data class Row(val targetId: String, val isVoice: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityModelsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = Prefs(this)
        modelManager = ModelManager(this, prefs)
        recommendedId = ModelCatalog.recommendedFor(deviceRamBytes()).id

        binding.backButton.setOnClickListener { finish() }

        val rows = ModelCatalog.MODELS.map { Row(it.id, false) } + Row(ModelCatalog.VOICE_ID, true)
        adapter = RowsAdapter(rows)
        binding.modelsRecycler.layoutManager = LinearLayoutManager(this)
        binding.modelsRecycler.adapter = adapter

        lifecycleScope.launch {
            DownloadBus.state.collect { state ->
                lastBusState = state
                adapter.notifyDataSetChanged()
                refreshStorage()
            }
        }
        refreshStorage()
    }

    override fun onResume() {
        super.onResume()
        refreshStorage()
        adapter.notifyDataSetChanged()
    }

    private fun refreshStorage() {
        val active = modelManager.activeModel()?.displayName ?: "none"
        val free = modelManager.freeBytes()
        // Storage forecast: what downloading the recommended model leaves free
        val rec = ModelCatalog.modelById(recommendedId)
        val forecast = if (rec != null && !modelManager.isDownloaded(rec.id) && free > 0) {
            val after = free - rec.totalBytes
            if (after > 0) " After ${rec.displayName}: " +
                "${ModelCatalog.formatSize(after)} free."
            else " Not enough space for ${rec.displayName}!"
        } else ""
        binding.storageText.text =
            "On-device files: ${ModelCatalog.formatSize(modelManager.storageUsedBytes())} · " +
                "Free: ${ModelCatalog.formatSize(free)}.$forecast " +
                "This phone has ${ModelCatalog.formatSize(deviceRamBytes())} RAM - " +
                "recommended: ${rec?.displayName}. " +
                "Active model: $active. " +
                "One model works with all characters."
    }

    private fun deviceRamBytes(): Long {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    private fun confirmDelete(row: Row) {
        AlertDialog.Builder(this)
            .setTitle("Delete ${modelManager.targetLabel(row.targetId)}?")
            .setMessage("This frees ${ModelCatalog.formatSize(modelManager.targetTotalBytes(row.targetId))} of storage. You can download it again anytime.")
            .setPositiveButton("Delete") { _, _ ->
                modelManager.deleteTarget(row.targetId)
                adapter.notifyDataSetChanged()
                refreshStorage()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    inner class RowsAdapter(private val rows: List<Row>) :
        RecyclerView.Adapter<RowsAdapter.VH>() {

        inner class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.modelName)
            val size: TextView = view.findViewById(R.id.modelSize)
            val badge: TextView = view.findViewById(R.id.modelBadge)
            val description: TextView = view.findViewById(R.id.modelDescription)
            val progress: ProgressBar = view.findViewById(R.id.modelProgress)
            val button: Button = view.findViewById(R.id.modelButton)
            val activeButton: Button = view.findViewById(R.id.modelActiveButton)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_model, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            val downloaded = modelManager.isDownloaded(row.targetId)
            val bus = lastBusState
            val running = bus?.targetId == row.targetId && bus.status == DownloadBus.Status.RUNNING

            if (row.isVoice) {
                holder.name.text = ModelCatalog.VOICE_NAME
                holder.size.text = ModelCatalog.formatSize(ModelCatalog.VOICE_TOTAL_BYTES)
                holder.badge.visibility = View.GONE
                holder.activeButton.visibility = View.GONE
                holder.description.text = when {
                    running -> {
                        val pct = (bus!!.bytesDone * 100 / maxOf(bus.bytesTotal, 1))
                        "Downloading HD voice… $pct% ${bus.speedText} ${bus.etaText}".trim()
                    }
                    downloaded -> "Downloaded ✓ Neural on-device voice for Arabic replies (used instead of Android voices)."
                    else -> "A natural neural voice that runs fully on-device - replaces the stock Android voice for Arabic."
                }
            } else {
                val model = ModelCatalog.modelById(row.targetId)!!
                holder.name.text = model.displayName
                holder.size.text = ModelCatalog.formatSize(model.totalBytes)
                // Badge: Recommended / Fits / Too heavy for this phone's RAM
                val fits = AlphaEngine.modelFitsDevice(this@ModelsActivity, model)
                holder.badge.visibility = View.VISIBLE
                holder.badge.text = when {
                    model.id == recommendedId -> "Recommended"
                    fits -> "Fits ✓"
                    else -> "Too heavy ⚠️"
                }
                val isActive = prefs.activeModelId == model.id
                holder.activeButton.visibility = if (downloaded) View.VISIBLE else View.GONE
                holder.activeButton.text = if (isActive) "Active ✓" else "Set active"
                holder.activeButton.isEnabled = !isActive
                // Health check: a corrupt/partial file gets flagged and the
                // row offers repair (delete + clean re-download) instead of
                // letting the engine crash on it later.
                val healthy = !downloaded || modelManager.isModelHealthy(model.id)
                if (downloaded && !healthy) {
                    modelManager.setModelBroken(model.id)
                }
                holder.description.text = when {
                    running -> {
                        val pct = (bus!!.bytesDone * 100 / maxOf(bus.bytesTotal, 1))
                        "Downloading… $pct% ${bus.speedText} ${bus.etaText}".trim() +
                            " · keeps going even if you leave this screen."
                    }
                    downloaded && !healthy ->
                        "⚠️ File looks corrupt - tap Delete then Download again to repair it."
                    downloaded && isActive -> "Downloaded ✓ verified ✓ and ACTIVE - this model answers every character."
                    downloaded -> "Downloaded ✓ verified ✓ ${model.quant} · tap \"Set active\" to use it with all characters."
                    else -> "${model.quant} · recommended for ${model.ramLabel} · one model works with all characters"
                }
                holder.activeButton.setOnClickListener {
                    // Warn before activating a model that is too heavy for
                    // this phone's RAM - that activation was the main crash.
                    if (!AlphaEngine.modelFitsDevice(this@ModelsActivity, model)) {
                        AlertDialog.Builder(this@ModelsActivity)
                            .setTitle("Heavy model ⚠️")
                            .setMessage(
                                "${model.displayName} needs more free RAM than this phone " +
                                    "usually has - it may close the app while loading. " +
                                    "Recommended for you: " +
                                    ModelCatalog.recommendedFor(deviceRamBytes()).displayName +
                                    ". Activate anyway?"
                            )
                            .setPositiveButton("Activate anyway") { _, _ ->
                                prefs.activeModelId = model.id
                                // One-shot: let the first load bypass the check
                                prefs.forceHeavyModel = true
                                notifyDataSetChanged()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    } else {
                        prefs.activeModelId = model.id
                        notifyDataSetChanged()
                    }
                }
            }

            when {
                running && bus != null -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress =
                        ((bus.bytesDone * 1000L) / maxOf(bus.bytesTotal, 1)).toInt()
                    holder.button.text = "Cancel"
                    holder.button.isEnabled = true
                    holder.button.setOnClickListener { DownloadService.cancel(this@ModelsActivity) }
                }
                downloaded -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = 1000
                    holder.button.text = "Delete"
                    holder.button.isEnabled = true
                    holder.button.setOnClickListener { confirmDelete(row) }
                }
                else -> {
                    holder.progress.visibility = View.GONE
                    holder.button.text = if (DownloadBus.isBusy()) "Queue" else "Download"
                    holder.button.isEnabled = true
                    holder.button.setOnClickListener {
                        DownloadService.start(this@ModelsActivity, row.targetId)
                        notifyDataSetChanged()
                    }
                }
            }
        }
    }
}
