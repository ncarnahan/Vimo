package com.vimo.editor.workspace

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.vimo.editor.R
import com.vimo.editor.ui.VimoTheme
import com.vimo.editor.ui.VimoThemes

class FileTreeAdapter(
    private val onClick: (FileTreeNode) -> Unit,
    private val onLongClick: (FileTreeNode) -> Unit
) : RecyclerView.Adapter<FileTreeAdapter.VH>() {

    private var nodes: List<FileTreeNode> = emptyList()
    private var activePath: String? = null
    private var theme: VimoTheme = VimoThemes.CATPPUCCIN_MOCHA

    fun applyTheme(newTheme: VimoTheme) {
        theme = newTheme
        notifyDataSetChanged()
    }

    fun submit(newNodes: List<FileTreeNode>, activeFilePath: String?) {
        nodes = newNodes
        activePath = activeFilePath
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_file_node, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = nodes.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val node = nodes[position]
        val dp = holder.itemView.resources.displayMetrics.density
        val startPad = (12 + node.depth * 16) * dp
        holder.itemView.setPadding(startPad.toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())

        val prefix = when {
            node.isDirectory && node.isExpanded -> "▾ "
            node.isDirectory -> "▸ "
            else -> "  "
        }
        holder.label.text = prefix + node.file.name
        val isActive = !node.isDirectory && node.file.absolutePath == activePath
        holder.label.setTypeface(null, if (node.isDirectory || isActive) Typeface.BOLD else Typeface.NORMAL)
        holder.label.setTextColor(if (isActive) theme.accent else theme.text)

        if (isActive) {
            holder.itemView.background = GradientDrawable().apply {
                setColor(theme.surfaceElevated)
                cornerRadius = 5f * dp
            }
        } else {
            holder.itemView.setBackgroundColor(Color.TRANSPARENT)
        }

        holder.itemView.setOnClickListener { onClick(node) }
        holder.itemView.setOnLongClickListener {
            onLongClick(node)
            true
        }
    }

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val label: TextView = view.findViewById(R.id.tv_node_name)
    }
}
