package com.vimo.editor.workspace

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.recyclerview.widget.RecyclerView
import com.vimo.editor.R
import com.vimo.editor.ui.VimoTheme
import com.vimo.editor.ui.VimoThemes

class OpenTabsAdapter(
    private val onSelect: (OpenBuffer) -> Unit,
    private val onClose: (OpenBuffer) -> Unit
) : RecyclerView.Adapter<OpenTabsAdapter.VH>() {

    private val tabs: MutableList<OpenBuffer> = mutableListOf()
    private var activePath: String? = null
    private var theme: VimoTheme = VimoThemes.CATPPUCCIN_MOCHA

    fun applyTheme(newTheme: VimoTheme) {
        theme = newTheme
        notifyDataSetChanged()
    }

    fun submit(newTabs: List<OpenBuffer>, currentPath: String?) {
        tabs.clear()
        tabs.addAll(newTabs)
        activePath = currentPath
        notifyDataSetChanged()
    }

    fun moveTab(fromPosition: Int, toPosition: Int) {
        if (fromPosition !in tabs.indices || toPosition !in tabs.indices || fromPosition == toPosition) return
        val item = tabs.removeAt(fromPosition)
        tabs.add(toPosition, item)
        notifyItemMoved(fromPosition, toPosition)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_open_tab, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = tabs.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val tab = tabs[position]
        val isActive = tab.path == activePath
        val dp = holder.itemView.resources.displayMetrics.density
        holder.title.text = if (tab.dirty) "${tab.name} •" else tab.name
        holder.title.setTextColor(if (isActive) theme.text else theme.textMuted)
        holder.closeBtn.setTextColor(theme.textMuted)

        val r = 6f * dp
        holder.itemView.background = GradientDrawable().apply {
            setColor(if (isActive) theme.surfaceElevated else theme.crust)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        holder.itemView.setOnClickListener { onSelect(tab) }
        holder.closeBtn.setOnClickListener { onClose(tab) }
        holder.closeBtn.contentDescription = "Close ${tab.name}"
        TooltipCompat.setTooltipText(holder.closeBtn, "Close tab")
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_tab_title)
        val closeBtn: TextView = view.findViewById(R.id.tv_tab_close)
    }
}
