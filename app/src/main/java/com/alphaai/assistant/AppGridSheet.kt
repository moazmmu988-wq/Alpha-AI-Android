package com.alphaai.assistant

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog

/**
 * A grid of every app he can open - the same PackageManager enumeration the
 * voice path uses, so an app he can launch by name is an app he can see here.
 * Reachable by voice ("افتح التطبيقات") and by the button next to the chat one.
 */
object AppGridSheet {

    /** The chat screen registers this so the model's tool can open the grid. */
    @Volatile
    var onOpen: (() -> Unit)? = null

    data class AppEntry(val label: String, val packageName: String)

    /** Launchable apps, system ones included, sorted by label. */
    fun apps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val out = mutableListOf<AppEntry>()
        val seen = HashSet<String>()
        val all = runCatching {
            pm.getInstalledApplications(android.content.pm.PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList())
        for (info in all) {
            val launch = runCatching { pm.getLaunchIntentForPackage(info.packageName) }
                .getOrNull() ?: continue
            if (launch.resolveActivity(pm) == null) continue
            if (!seen.add(info.packageName)) continue
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrDefault(info.packageName)
            out.add(AppEntry(label, info.packageName))
        }
        return out.sortedBy { it.label.lowercase() }
    }

    fun show(activity: Activity) {
        val sheet = BottomSheetDialog(activity)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 0)
        }
        val title = TextView(activity).apply {
            text = "التطبيقات"
            textSize = 18f
            setTextColor(Color.parseColor("#0F172A"))
        }
        val search = EditText(activity).apply {
            hint = "دوّر على تطبيق…"
            isSingleLine = true
            textSize = 15f
        }
        val grid = RecyclerView(activity).apply {
            layoutManager = GridLayoutManager(activity, 4)
            setPadding(0, 12, 0, 24)
        }
        root.addView(title)
        root.addView(search)
        root.addView(grid)

        val all = apps(activity)
        val shown = ArrayList(all)
        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val cell = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(8, 14, 8, 14)
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    )
                }
                val icon = ImageView(parent.context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(parent.context, 44), dp(parent.context, 44))
                }
                val label = TextView(parent.context).apply {
                    textSize = 10f
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setTextColor(Color.parseColor("#334155"))
                }
                cell.addView(icon)
                cell.addView(label)
                return object : RecyclerView.ViewHolder(cell) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val entry = shown[position]
                val cell = holder.itemView as LinearLayout
                val icon = cell.getChildAt(0) as ImageView
                val label = cell.getChildAt(1) as TextView
                label.text = entry.label
                icon.setImageDrawable(
                    runCatching {
                        activity.packageManager.getApplicationIcon(entry.packageName)
                    }.getOrNull()
                )
                cell.setOnClickListener {
                    open(activity, entry.packageName)
                    sheet.dismiss()
                }
            }

            override fun getItemCount(): Int = shown.size
        }
        grid.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {}
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                shown.clear()
                if (q.isEmpty()) shown.addAll(all)
                else shown.addAll(all.filter { it.label.lowercase().contains(q) })
                adapter.notifyDataSetChanged()
            }
        })
        sheet.setContentView(root)
        sheet.show()
    }

    fun open(context: Context, packageName: String) {
        val intent = runCatching { context.packageManager.getLaunchIntentForPackage(packageName) }
            .getOrNull() ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
