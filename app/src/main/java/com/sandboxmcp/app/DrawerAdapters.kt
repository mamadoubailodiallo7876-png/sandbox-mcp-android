package com.sandboxmcp.app

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val icon: Drawable?
)

class DrawerAppAdapter(
    private val onClick: (InstalledAppItem) -> Unit,
    private val onLongClick: (InstalledAppItem, View) -> Unit
) : RecyclerView.Adapter<DrawerAppAdapter.ViewHolder>() {

    private val items = mutableListOf<InstalledAppItem>()
    private var activeMcpPackages: Set<String> = emptySet()

    fun submitList(newItems: List<InstalledAppItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun setActiveMcpPackages(packages: Set<String>) {
        if (activeMcpPackages == packages) return
        activeMcpPackages = packages
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_drawer_app, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.label.text = item.label
        if (item.icon != null) {
            holder.icon.setImageDrawable(item.icon)
        } else {
            holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
        }
        val isMcpActive = item.packageName in activeMcpPackages
        if (isMcpActive) {
            holder.mcpDot.visibility = View.VISIBLE
            if (holder.mcpDot.animation == null) {
                val blink = AlphaAnimation(1.0f, 0.2f).apply {
                    duration = 550L
                    repeatMode = Animation.REVERSE
                    repeatCount = Animation.INFINITE
                }
                holder.mcpDot.startAnimation(blink)
            }
        } else {
            holder.mcpDot.clearAnimation()
            holder.mcpDot.visibility = View.GONE
        }
        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.setOnLongClickListener {
            onLongClick(item, it)
            true
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        holder.mcpDot.clearAnimation()
        super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivAppIcon)
        val mcpDot: View = view.findViewById(R.id.vMcpActiveDot)
        val label: TextView = view.findViewById(R.id.tvAppLabel)
    }
}

class PickerAppAdapter(
    private val allItems: List<InstalledAppItem>,
    initialSelected: Set<String>
) : RecyclerView.Adapter<PickerAppAdapter.ViewHolder>() {

    private val selectedPackages = initialSelected.toMutableSet()
    private val filteredItems = allItems.toMutableList()

    fun getSelectedPackages(): Set<String> = selectedPackages.toSet()

    fun filter(query: String) {
        val q = query.trim().lowercase()
        filteredItems.clear()
        if (q.isEmpty()) {
            filteredItems.addAll(allItems)
        } else {
            filteredItems.addAll(
                allItems.filter {
                    it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            )
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_picker_app, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = filteredItems[position]
        holder.label.text = item.label
        holder.pkg.text = item.packageName
        if (item.icon != null) {
            holder.icon.setImageDrawable(item.icon)
        } else {
            holder.icon.setImageResource(android.R.drawable.sym_def_app_icon)
        }
        holder.checkBox.setOnCheckedChangeListener(null)
        holder.checkBox.isChecked = selectedPackages.contains(item.packageName)
        holder.checkBox.isClickable = false
        holder.checkBox.isFocusable = false

        holder.itemView.setOnClickListener {
            val nowChecked = !selectedPackages.contains(item.packageName)
            if (nowChecked) {
                selectedPackages.add(item.packageName)
            } else {
                selectedPackages.remove(item.packageName)
            }
            holder.checkBox.isChecked = nowChecked
        }
    }

    override fun getItemCount(): Int = filteredItems.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val icon: ImageView = view.findViewById(R.id.ivPickerIcon)
        val label: TextView = view.findViewById(R.id.tvPickerLabel)
        val pkg: TextView = view.findViewById(R.id.tvPickerPackage)
        val checkBox: CheckBox = view.findViewById(R.id.cbPickerSelected)
    }
}
