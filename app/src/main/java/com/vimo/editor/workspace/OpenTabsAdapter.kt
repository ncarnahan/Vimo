package com.vimo.editor.workspace

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.vimo.editor.R

class OpenTabsAdapter(
    private val onSelect: (OpenBuffer) -> Unit,
    private val onClose: (OpenBuffer) -> Unit
) : RecyclerView.Adapter<OpenTabsAdapter.VH>() {

    private var tabs: List<OpenBuffer> = emptyList()
    private var activePath: String? = null

    fun submit(newTabs: List<OpenBuffer>, currentPath: String?) {
        tabs = newTabs
        activePath = currentPath
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_open_tab, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = tabs.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val tab = tabs[position]
        val isActive = tab.path == activePath
        holder.title.text = if (tab.dirty) "${tab.name} •" else tab.name
        holder.itemView.isSelected = isActive
        holder.itemView.setOnClickListener { onSelect(tab) }
        holder.closeBtn.setOnClickListener { onClose(tab) }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val title: TextView = view.findViewById(R.id.tv_tab_title)
        val closeBtn: TextView = view.findViewById(R.id.tv_tab_close)
    }
}
