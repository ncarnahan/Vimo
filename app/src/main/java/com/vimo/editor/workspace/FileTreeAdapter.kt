package com.vimo.editor.workspace

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.vimo.editor.R

class FileTreeAdapter(
    private val onClick: (FileTreeNode) -> Unit,
    private val onLongClick: (FileTreeNode) -> Unit
) : RecyclerView.Adapter<FileTreeAdapter.VH>() {

    private var nodes: List<FileTreeNode> = emptyList()
    private var activePath: String? = null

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
        holder.itemView.isActivated = isActive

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
