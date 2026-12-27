package com.vimo.editor.ui

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vimo.editor.AppPrefs
import com.vimo.editor.R
import com.vimo.editor.sync.DropboxSyncProvider
import com.vimo.editor.sync.RemoteFolder
import com.vimo.editor.workspace.Workspace
import com.vimo.editor.workspace.WorkspaceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

object SyncSettingsDialog {

    fun show(
        context: Context,
        scope: CoroutineScope,
        prefs: AppPrefs,
        dropbox: DropboxSyncProvider,
        workspaceStore: WorkspaceStore,
        activeWorkspace: Workspace,
        lastStatus: String,
        onWorkspaceLinked: (Workspace) -> Unit,
        onManualSyncRequested: () -> Unit
    ) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_sync_settings, null)
        val etAppKey = view.findViewById<EditText>(R.id.et_dropbox_app_key)
        val tvAuthStatus = view.findViewById<TextView>(R.id.tv_dropbox_status)
        val btnConnect = view.findViewById<Button>(R.id.btn_dropbox_connect)
        val btnPickFolder = view.findViewById<Button>(R.id.btn_dropbox_pick_folder)
        val btnSyncNow = view.findViewById<Button>(R.id.btn_sync_now)
        val tvGuide = view.findViewById<TextView>(R.id.tv_dropbox_guide)

        etAppKey.setText(prefs.dropboxAppKey)
        tvGuide.text = """
            Quick Dropbox PKCE Setup (2 min, no client secret):
            1. Go to dropbox.com/developers/apps -> Create app -> Scoped access -> Full Dropbox (or App folder).
            2. In Permissions tab, enable files.metadata.read, files.content.read, files.content.write -> Submit.
            3. In Settings tab -> OAuth 2 Redirect URIs, add: vimo://oauth/dropbox
            4. Copy your App Key above (or put dropbox.appKey=... in local.properties).
        """.trimIndent()

        fun refreshState() {
            val connected = dropbox.isAuthenticated()
            val wsLine = if (activeWorkspace.isCloudSynced) {
                "Active workspace: ${activeWorkspace.name} -> Dropbox:${activeWorkspace.remotePath.orEmpty().ifEmpty { "/" }}"
            } else {
                "Active workspace: ${activeWorkspace.name} (local only)"
            }
            tvAuthStatus.text = buildString {
                append(if (connected) "Status: Connected to Dropbox\n" else "Status: Not connected\n")
                append(wsLine)
                if (lastStatus.isNotBlank()) append("\nLast sync: $lastStatus")
            }
            btnConnect.text = if (connected) "Disconnect Dropbox" else "Connect Dropbox (PKCE)"
            btnPickFolder.isEnabled = connected
            btnSyncNow.isEnabled = connected && activeWorkspace.isCloudSynced
        }

        refreshState()

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Cloud Sync (Dropbox)")
            .setView(view)
            .setNegativeButton("Close", null)
            .create()

        btnConnect.setOnClickListener {
            if (dropbox.isAuthenticated()) {
                dropbox.disconnect()
                refreshState()
                Toast.makeText(context, "Disconnected from Dropbox", Toast.LENGTH_SHORT).show()
            } else {
                val key = etAppKey.text.toString().trim()
                if (key.isBlank()) {
                    Toast.makeText(context, "Enter your Dropbox App Key first", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                prefs.dropboxAppKey = key
                val url = dropbox.buildAuthorizeUrl()
                dialog.dismiss()
                CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url))
            }
        }

        btnPickFolder.setOnClickListener {
            showDropboxFolderBrowser(
                context = context,
                scope = scope,
                dropbox = dropbox,
                workspaceStore = workspaceStore,
                onSelected = { ws ->
                    dialog.dismiss()
                    onWorkspaceLinked(ws)
                }
            )
        }

        btnSyncNow.setOnClickListener {
            dialog.dismiss()
            onManualSyncRequested()
        }

        dialog.show()
    }

    private fun showDropboxFolderBrowser(
        context: Context,
        scope: CoroutineScope,
        dropbox: DropboxSyncProvider,
        workspaceStore: WorkspaceStore,
        onSelected: (Workspace) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, 0)
        }
        val tvPath = TextView(context).apply {
            text = "Current folder: /"
            textSize = 13f
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        val tvHint = TextView(context).apply {
            text = "Tap a folder to open it, or tap \"Use This Folder\" to mirror it."
            textSize = 12f
            alpha = 0.75f
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        val listView = ListView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (320 * dp).toInt()
            )
        }
        container.addView(tvPath)
        container.addView(tvHint)
        container.addView(listView)

        var currentPath = ""
        var currentFolders: List<RemoteFolder> = emptyList()
        var hasParentRow = false
        val labels = mutableListOf<String>()
        val adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, labels)
        listView.adapter = adapter

        fun loadFolder(path: String) {
            currentPath = path
            tvPath.text = "Current folder: ${path.ifEmpty { "/" }}"
            labels.clear()
            labels.add("Loading...")
            adapter.notifyDataSetChanged()
            listView.isEnabled = false

            scope.launch {
                val res = runCatching { dropbox.listRemoteFolders(path) }
                listView.isEnabled = true
                res.onFailure { err ->
                    labels.clear()
                    if (path.isNotEmpty()) {
                        hasParentRow = true
                        labels.add("⬆ .. (Up)")
                    } else {
                        hasParentRow = false
                    }
                    labels.add("Error: ${err.message}")
                    currentFolders = emptyList()
                    adapter.notifyDataSetChanged()
                }.onSuccess { folders ->
                    currentFolders = folders
                    labels.clear()
                    hasParentRow = path.isNotEmpty()
                    if (hasParentRow) {
                        labels.add("⬆ .. (Up)")
                    }
                    if (folders.isEmpty()) {
                        labels.add("(No subfolders here)")
                    } else {
                        for (f in folders) {
                            labels.add("📁 ${f.name}")
                        }
                    }
                    adapter.notifyDataSetChanged()
                }
            }
        }

        val browserDialog = MaterialAlertDialogBuilder(context)
            .setTitle("Browse Dropbox Folders")
            .setView(container)
            .setPositiveButton("Use This Folder") { _, _ ->
                val folderName = if (currentPath.isEmpty()) "Dropbox" else currentPath.substringAfterLast('/')
                val safeRelativeLocal = if (currentPath.isEmpty()) {
                    "Dropbox"
                } else {
                    currentPath.trimStart('/')
                }
                val localDir = File(workspaceStore.defaultBaseDirectory(), safeRelativeLocal)
                val ws = workspaceStore.createSyncedWorkspace(
                    name = folderName,
                    providerId = DropboxSyncProvider.PROVIDER_ID,
                    remotePath = currentPath,
                    localPath = localDir.absolutePath
                )
                onSelected(ws)
            }
            .setNegativeButton("Cancel", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            if (hasParentRow && position == 0) {
                val parent = currentPath.substringBeforeLast('/', "")
                loadFolder(parent)
                return@setOnItemClickListener
            }
            val folderIdx = if (hasParentRow) position - 1 else position
            val picked = currentFolders.getOrNull(folderIdx) ?: return@setOnItemClickListener
            loadFolder(picked.path)
        }

        browserDialog.show()
        loadFolder("")
    }
}
