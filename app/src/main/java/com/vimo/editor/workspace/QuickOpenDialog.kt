package com.vimo.editor.workspace

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ListView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vimo.editor.R
import java.io.File

object QuickOpenDialog {
    fun show(
        context: Context,
        files: List<Pair<File, String>>,
        onFileSelected: (File) -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_quick_open, null)
        val input = view.findViewById<EditText>(R.id.et_quick_query)
        val listView = view.findViewById<ListView>(R.id.lv_quick_results)

        var filtered = files
        val adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, filtered.map { it.second }.toMutableList())
        listView.adapter = adapter

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Quick Open File")
            .setView(view)
            .setNegativeButton("Close", null)
            .create()

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                filtered = if (q.isEmpty()) {
                    files
                } else {
                    files.filter { (_, rel) -> fuzzyMatches(rel.lowercase(), q) }
                        .sortedByDescending { (_, rel) -> fuzzyScore(rel.lowercase(), q) }
                }
                adapter.clear()
                adapter.addAll(filtered.map { it.second })
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        fun openFirstMatch(): Boolean {
            val first = filtered.firstOrNull()?.first ?: return false
            dialog.dismiss()
            onFileSelected(first)
            return true
        }

        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                openFirstMatch()
            } else false
        }

        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN) {
                openFirstMatch()
            } else false
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            filtered.getOrNull(position)?.first?.let { f ->
                dialog.dismiss()
                onFileSelected(f)
            }
        }

        dialog.show()
        input.requestFocus()
    }

    private fun fuzzyMatches(text: String, query: String): Boolean {
        if (text.contains(query)) return true
        var qi = 0
        for (ch in text) {
            if (ch == query[qi]) {
                qi++
                if (qi == query.length) return true
            }
        }
        return false
    }

    private fun fuzzyScore(text: String, query: String): Int {
        if (text.endsWith(query)) return 100
        if (text.contains(query)) return 50 - text.indexOf(query).coerceAtMost(40)
        return 10
    }
}
