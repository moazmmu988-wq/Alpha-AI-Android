package com.alphaai.assistant

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.alphaai.assistant.databinding.ActivityModelsBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** On-device model gallery (demo UI with simulated downloads). */
class ModelsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityModelsBinding

    data class ModelItem(
        val name: String,
        val size: String,
        val description: String,
        var progress: Int = 0,
        var state: State = State.NOT_DOWNLOADED
    )

    enum class State { NOT_DOWNLOADED, DOWNLOADING, DOWNLOADED }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityModelsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.backButton.setOnClickListener { finish() }

        val models = mutableListOf(
            ModelItem("Alpha Mini (on-device)", "1.1 GB", "Fast offline replies for simple questions."),
            ModelItem("Alpha Voice Pack", "380 MB", "Better offline speech recognition quality."),
            ModelItem("Alpha Vision", "2.4 GB", "Understand photos you share in chat.")
        )

        binding.modelsRecycler.layoutManager = LinearLayoutManager(this)
        binding.modelsRecycler.adapter = ModelsAdapter(models, lifecycleScope)
    }

    class ModelsAdapter(
        private val items: MutableList<ModelItem>,
        private val scope: kotlinx.coroutines.CoroutineScope
    ) : RecyclerView.Adapter<ModelsAdapter.VH>() {

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.modelName)
            val size: TextView = view.findViewById(R.id.modelSize)
            val description: TextView = view.findViewById(R.id.modelDescription)
            val progress: ProgressBar = view.findViewById(R.id.modelProgress)
            val button: Button = view.findViewById(R.id.modelButton)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_model, parent, false)
            return VH(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.name.text = item.name
            holder.size.text = item.size
            holder.description.text = item.description
            bindState(holder, item)
            holder.button.setOnClickListener {
                if (item.state == State.NOT_DOWNLOADED) {
                    item.state = State.DOWNLOADING
                    bindState(holder, item)
                    scope.launch {
                        while (item.progress < 100) {
                            delay(120)
                            item.progress += 2
                            holder.progress.progress = item.progress
                        }
                        item.state = State.DOWNLOADED
                        bindState(holder, item)
                    }
                }
            }
        }

        private fun bindState(holder: VH, item: ModelItem) {
            when (item.state) {
                State.NOT_DOWNLOADED -> {
                    holder.progress.visibility = View.GONE
                    holder.button.text = "Download"
                    holder.button.isEnabled = true
                }
                State.DOWNLOADING -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = item.progress
                    holder.button.text = "Downloading…"
                    holder.button.isEnabled = false
                }
                State.DOWNLOADED -> {
                    holder.progress.visibility = View.VISIBLE
                    holder.progress.progress = 100
                    holder.button.text = "Downloaded ✓"
                    holder.button.isEnabled = false
                }
            }
        }
    }
}
