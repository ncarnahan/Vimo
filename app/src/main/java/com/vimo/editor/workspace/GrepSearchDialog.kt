package com.vimo.editor.workspace

import android.content.Context
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vimo.editor.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object GrepSearchDialog {
    fun show(
        context: Context,
        scope: CoroutineScope,
        store: WorkspaceStore,
        workspaceRoot: File,
        onResultSelected: (GrepResult) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_grep_search, null)
        val input = view.findViewById<EditText>(R.id.et_grep_query)
        val cbRegex = view.findViewById<CheckBox>(R.id.cb_grep_regex)
        val btnSearch = view.findViewById<Button>(R.id.btn_grep_go)
        val tvStatus = view.findViewById<TextView>(R.id.tv_grep_status)
        val listView = view.findViewById<ListView>(R.id.lv_grep_results)

        var currentResults = emptyList<GrepResult>()
        val adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, mutableListOf<String>())
        listView.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Search in Workspace (Grep)")
            .setView(view)
            .setNegativeButton("Close", null)
            .create()

        fun runSearch() {
            val q = input.text.toString().trim()
            if (q.isEmpty()) return
            tvStatus.text = "Searching..."
            scope.launch {
                val results = withContext(Dispatchers.IO) {
                    store.grepWorkspace(workspaceRoot, q, useRegex = cbRegex.isChecked)
                }
                currentResults = results
                tvStatus.text = "${results.size} match${if (results.size == 1) "" else "es"}"
                adapter.clear()
                adapter.addAll(results.map { "${it.relativePath}:${it.lineNumber}\n  ${it.linePreview}" })
                adapter.notifyDataSetChanged()
            }
        }

        btnSearch.setOnClickListener { runSearch() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else false
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            currentResults.getOrNull(position)?.let { res ->
                dialog.dismiss()
                onResultSelected(res)
            }
        }

        dialog.show()
        input.requestFocus()
    }
}
