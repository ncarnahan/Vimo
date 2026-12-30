package com.vimo.editor

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.vimo.editor.databinding.ActivityMainBinding
import com.vimo.editor.editor.TextMateSetup
import com.vimo.editor.sync.DropboxSyncProvider
import com.vimo.editor.sync.SyncFilter
import com.vimo.editor.sync.SyncStateDb
import com.vimo.editor.sync.WorkspaceSyncEngine
import com.vimo.editor.ui.SettingsBottomSheet
import com.vimo.editor.ui.SyncSettingsDialog
import com.vimo.editor.ui.VimoTheme
import com.vimo.editor.ui.VimoThemes
import com.vimo.editor.workspace.FileTreeAdapter
import com.vimo.editor.workspace.FileTreeNode
import com.vimo.editor.workspace.GrepSearchDialog
import com.vimo.editor.workspace.OpenBuffer
import com.vimo.editor.workspace.OpenTabsAdapter
import com.vimo.editor.workspace.QuickOpenDialog
import com.vimo.editor.workspace.SafeWorkspaceCleaner
import com.vimo.editor.workspace.Workspace
import com.vimo.editor.workspace.WorkspaceStore
import com.vimo.vimcore.ExCommandAction
import com.vimo.vimcore.SpecialKey
import com.vimo.vimcore.VimKey
import com.vimo.vimcore.VimMode
import com.vimo.vimcore.VimPos
import com.vimo.vimcore.VimUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private var reopenSettingsAfterRecreate: Boolean = false
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var workspaceStore: WorkspaceStore
    private lateinit var syncDb: SyncStateDb
    private lateinit var dropboxProvider: DropboxSyncProvider
    private lateinit var syncEngine: WorkspaceSyncEngine

    private lateinit var fileTreeAdapter: FileTreeAdapter
    private lateinit var openTabsAdapter: OpenTabsAdapter

    private var workspaces: MutableList<Workspace> = mutableListOf()
    private lateinit var activeWorkspace: Workspace
    private val expandedDirs = mutableSetOf<String>()

    private val openBuffers = mutableListOf<OpenBuffer>()
    private var activeBuffer: OpenBuffer? = null

    private var syncJob: Job? = null
    private var lastSyncSummary: String = ""
    private var syncProgressText: String = ""
    private var isSyncing: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        val desiredNightMode = if (prefs.isDarkTheme) {
            AppCompatDelegate.MODE_NIGHT_YES
        } else {
            AppCompatDelegate.MODE_NIGHT_NO
        }
        if (AppCompatDelegate.getDefaultNightMode() != desiredNightMode) {
            AppCompatDelegate.setDefaultNightMode(desiredNightMode)
        }

        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        workspaceStore = WorkspaceStore(this)
        syncDb = SyncStateDb(this)
        dropboxProvider = DropboxSyncProvider(prefs)
        syncEngine = WorkspaceSyncEngine(syncDb, mapOf(DropboxSyncProvider.PROVIDER_ID to dropboxProvider))

        TextMateSetup.ensureInitialized(this)

        setupEditor()
        setupTopBar()
        setupDrawerAndTree()
        setupTabs()
        setupExtraKeysBar()
        applyVisualSettings()

        loadInitialWorkspace()
        handleOAuthIntent(intent)

        if (reopenSettingsAfterRecreate) {
            reopenSettingsAfterRecreate = false
            binding.root.post { showSettingsSheet() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        updateStoragePermissionBanner()
        if (::activeWorkspace.isInitialized && activeWorkspace.isCloudSynced && dropboxProvider.isAuthenticated()) {
            triggerSync(debounced = false)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Intercept hardware Ctrl+Tab / Ctrl+Shift+Tab before Android's focus-traversal consumes Tab
        if (event.keyCode == KeyEvent.KEYCODE_TAB && event.isCtrlPressed) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                cycleBuffer(if (event.isShiftPressed) -1 else 1)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ==================== EDITOR SETUP ====================

    private fun setupEditor() {
        val editor = binding.editor
        val gutter = binding.gutterView
        editor.linkedGutter = gutter
        gutter.attachEditor(editor)

        val font = runCatching {
            Typeface.createFromAsset(assets, "fonts/JetBrainsMono-Regular.ttf")
        }.getOrDefault(Typeface.MONOSPACE)
        editor.typefaceText = font
        gutter.setEditorTypeface(font)

        gutter.onLineTapped = { lineIdx ->
            editor.vimJumpToLine(lineIdx)
        }

        editor.onVimStateChanged = { st ->
            renderVimStatusBar(st)
            activeBuffer?.cursor = st.cursor
        }

        editor.onBufferModified = {
            activeBuffer?.let { buf ->
                if (!buf.dirty) {
                    buf.dirty = true
                    refreshTabs()
                }
            }
        }

        editor.onCtrlStickyConsumed = {
            binding.keyCtrl.isSelected = false
            styleKeycap(binding.keyCtrl, VimoThemes.byId(prefs.themeId), selected = false)
        }

        editor.onExAction = { action ->
            when (action) {
                is ExCommandAction.Save -> saveActiveBuffer()
                is ExCommandAction.SaveAs -> saveActiveBufferAs(action.path)
                is ExCommandAction.Quit -> closeActiveBuffer(force = action.force)
                is ExCommandAction.SaveAndQuit -> {
                    saveActiveBuffer()
                    closeActiveBuffer(force = true)
                }
                is ExCommandAction.EditFile -> openRelativeOrAbsolutePath(action.path)
                is ExCommandAction.NextBuffer -> cycleBuffer(delta = 1)
                is ExCommandAction.PrevBuffer -> cycleBuffer(delta = -1)
                is ExCommandAction.CloseBuffer -> closeActiveBuffer(force = action.force)
                is ExCommandAction.ListBuffers -> showOpenBuffersDialog()
                is ExCommandAction.QuickOpen -> openQuickOpenDialog()
                is ExCommandAction.SetOption -> {
                    when (action.name) {
                        "relativenumber" -> {
                            prefs.relativeLineNumbers = action.boolValue
                            binding.gutterView.setRelativeMode(action.boolValue)
                        }
                        "wrap" -> {
                            prefs.wordWrap = action.boolValue
                        }
                    }
                }
                else -> {}
            }
        }
    }

    private fun activeTheme(): VimoTheme = VimoThemes.byId(prefs.themeId)

    private fun styleKeycap(tv: TextView, theme: VimoTheme, selected: Boolean = false, textColorOverride: Int? = null) {
        val dp = resources.displayMetrics.density
        tv.background = GradientDrawable().apply {
            setColor(if (selected) theme.accent else theme.surfaceElevated)
            cornerRadius = 6f * dp
        }
        tv.setTextColor(textColorOverride ?: if (selected) theme.onAccent else theme.text)
    }

    private fun applyVisualSettings() {
        val theme = activeTheme()
        val editor = binding.editor
        TextMateSetup.applyTheme(editor, theme)
        editor.applyTheme(theme)
        editor.setTextSize(prefs.fontSizeSp)
        editor.setWordwrap(prefs.wordWrap)
        editor.vimEngine.tabStop = prefs.tabWidth
        editor.vimEngine.expandTab = prefs.expandTab
        editor.vimEngine.jkTimeoutMs = prefs.jkTimeoutMs
        editor.vimEngine.setRelativeNumbers(prefs.relativeLineNumbers)
        editor.vimEngine.setWordWrap(prefs.wordWrap)

        binding.gutterView.applyTheme(theme)
        binding.gutterView.setRelativeMode(prefs.relativeLineNumbers)
        binding.gutterView.syncMetrics()

        // Apply active VimoTheme palette to all app chrome
        window.statusBarColor = theme.crust
        window.navigationBarColor = theme.crust
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !theme.isDark
            isAppearanceLightNavigationBars = !theme.isDark
        }

        binding.drawerLayout.setBackgroundColor(theme.bg)
        binding.topBar.setBackgroundColor(theme.crust)
        binding.rvOpenTabs.setBackgroundColor(theme.crust)
        binding.vimStatusBar.setBackgroundColor(theme.surface)
        binding.extraKeysBar.setBackgroundColor(theme.crust)
        binding.drawerPane.setBackgroundColor(theme.surface)

        binding.tvWorkspaceTitle.setTextColor(theme.text)
        binding.btnDrawer.setTextColor(theme.text)
        binding.btnQuickOpen.setTextColor(theme.text)
        binding.btnGrep.setTextColor(theme.text)
        binding.btnSave.setTextColor(theme.green)
        binding.btnSync.setTextColor(theme.accent)
        binding.btnMenu.setTextColor(theme.text)

        binding.tvVimStatus.setTextColor(theme.text)
        binding.tvVimPending.setTextColor(theme.yellow)
        binding.tvVimPos.setTextColor(theme.textMuted)

        binding.tvDrawerWorkspace.setTextColor(theme.text)
        binding.tvDrawerPath.setTextColor(theme.textMuted)
        styleKeycap(binding.btnSwitchWorkspace, theme, textColorOverride = theme.accent)
        styleKeycap(binding.btnNewFile, theme)
        styleKeycap(binding.btnNewFolder, theme)
        styleKeycap(binding.btnDrawerRefresh, theme)
        styleKeycap(binding.btnGrantStorage, theme, textColorOverride = theme.yellow)

        styleKeycap(binding.keyEsc, theme, textColorOverride = theme.peach)
        styleKeycap(binding.keyCtrl, theme, selected = binding.editor.ctrlStickyArmed)
        val scrollKeys = binding.extraKeysScrollContainer
        for (i in 0 until scrollKeys.childCount) {
            (scrollKeys.getChildAt(i) as? TextView)?.let { styleKeycap(it, theme) }
        }

        if (::openTabsAdapter.isInitialized) openTabsAdapter.applyTheme(theme)
        if (::fileTreeAdapter.isInitialized) fileTreeAdapter.applyTheme(theme)
        renderVimStatusBar(editor.vimState)
    }

    // ==================== TOP BAR & MENUS ====================

    private fun attachTooltip(view: View, text: String) {
        view.contentDescription = text
        TooltipCompat.setTooltipText(view, text)
    }

    private fun openQuickOpenDialog() {
        val files = workspaceStore.listAllFiles(activeWorkspace.rootDir)
        QuickOpenDialog.show(this, files) { file -> openFile(file) }
    }

    private fun setupTopBar() {
        attachTooltip(binding.btnDrawer, "Open file tree & workspaces")
        attachTooltip(binding.btnQuickOpen, "Quick open file (Ctrl+P)")
        attachTooltip(binding.btnGrep, "Search text across workspace (grep)")
        attachTooltip(binding.btnSave, "Save current file (:w)")
        attachTooltip(binding.btnSync, "Cloud sync & Dropbox settings")
        attachTooltip(binding.btnMenu, "Editor settings & themes")

        binding.btnDrawer.setOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.btnQuickOpen.setOnClickListener {
            openQuickOpenDialog()
        }
        binding.btnGrep.setOnClickListener {
            GrepSearchDialog.show(this, lifecycleScope, workspaceStore, activeWorkspace.rootDir) { match ->
                openFile(match.file, VimPos((match.lineNumber - 1).coerceAtLeast(0), 0))
            }
        }
        binding.btnSave.setOnClickListener {
            saveActiveBuffer()
        }
        binding.btnSync.setOnClickListener {
            SyncSettingsDialog.show(
                context = this,
                scope = lifecycleScope,
                prefs = prefs,
                dropbox = dropboxProvider,
                workspaceStore = workspaceStore,
                activeWorkspace = activeWorkspace,
                lastStatus = lastSyncSummary,
                onWorkspaceLinked = { ws ->
                    workspaces = workspaceStore.loadWorkspaces()
                    switchWorkspace(ws)
                    triggerSync(debounced = false)
                },
                onManualSyncRequested = { triggerSync(debounced = false) }
            )
        }
        binding.btnMenu.setOnClickListener {
            showSettingsSheet()
        }
    }

    private fun showSettingsSheet() {
        SettingsBottomSheet.show(
            context = this,
            prefs = prefs,
            hasAllFilesAccess = workspaceStore.hasAllFilesAccess(),
            onSettingsChanged = { applyVisualSettings() },
            onThemeSelected = { theme, darkModeChanged ->
                if (darkModeChanged) {
                    reopenSettingsAfterRecreate = true
                    AppCompatDelegate.setDefaultNightMode(
                        if (theme.isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
                    )
                } else {
                    applyVisualSettings()
                }
            },
            onAddLocalWorkspace = { promptAddLocalWorkspace() },
            onOpenCloudSync = { binding.btnSync.performClick() },
            onManageWorkspaces = { showManageWorkspacesDialog() },
            onOpenStoragePermission = { openAllFilesAccessSettings() }
        )
    }

    // ==================== DRAWER, WORKSPACES & FILE TREE ====================

    private fun setupDrawerAndTree() {
        fileTreeAdapter = FileTreeAdapter(
            onClick = { node ->
                if (node.isDirectory) {
                    val path = node.file.absolutePath
                    if (!expandedDirs.add(path)) expandedDirs.remove(path)
                    refreshFileTree()
                } else {
                    openFile(node.file)
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                }
            },
            onLongClick = { node -> showFileNodeContextMenu(node) }
        )
        binding.rvFileTree.layoutManager = LinearLayoutManager(this)
        binding.rvFileTree.adapter = fileTreeAdapter

        attachTooltip(binding.btnSwitchWorkspace, "Switch, add, or clean up workspaces")
        attachTooltip(binding.btnNewFile, "Create new file in workspace")
        attachTooltip(binding.btnNewFolder, "Create new folder in workspace")
        attachTooltip(binding.btnDrawerRefresh, "Refresh file tree & sync")

        binding.btnSwitchWorkspace.setOnClickListener { showWorkspaceSwitcher() }
        binding.btnNewFile.setOnClickListener { promptCreateEntry(activeWorkspace.rootDir, isFolder = false) }
        binding.btnNewFolder.setOnClickListener { promptCreateEntry(activeWorkspace.rootDir, isFolder = true) }
        binding.btnDrawerRefresh.setOnClickListener {
            refreshFileTree()
            if (activeWorkspace.isCloudSynced) triggerSync(debounced = false)
        }
        binding.btnGrantStorage.setOnClickListener { openAllFilesAccessSettings() }
    }

    private fun setupTabs() {
        openTabsAdapter = OpenTabsAdapter(
            onSelect = { buf -> activateBuffer(buf) },
            onClose = { buf -> closeBuffer(buf, force = false) }
        )
        binding.rvOpenTabs.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.rvOpenTabs.adapter = openTabsAdapter

        val dragCallback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (from !in openBuffers.indices || to !in openBuffers.indices) return false
                val moved = openBuffers.removeAt(from)
                openBuffers.add(to, moved)
                openTabsAdapter.moveTab(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    viewHolder.itemView.animate().scaleX(1.06f).scaleY(1.06f).alpha(0.9f).setDuration(100).start()
                    viewHolder.itemView.elevation = 8f * resources.displayMetrics.density
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(100).start()
                viewHolder.itemView.elevation = 0f
            }
        }
        ItemTouchHelper(dragCallback).attachToRecyclerView(binding.rvOpenTabs)
    }

    private fun loadInitialWorkspace() {
        workspaces = workspaceStore.loadWorkspaces()
        val savedId = prefs.activeWorkspaceId
        val target = workspaces.firstOrNull { it.id == savedId } ?: workspaces.first()
        switchWorkspace(target)
    }

    private fun switchWorkspace(ws: Workspace) {
        activeWorkspace = ws
        prefs.activeWorkspaceId = ws.id
        ws.rootDir.mkdirs()

        val cloudTag = if (ws.isCloudSynced) " ☁" else ""
        binding.tvWorkspaceTitle.text = "${ws.name}$cloudTag"
        binding.tvDrawerWorkspace.text = "${ws.name}$cloudTag"
        binding.tvDrawerPath.text = ws.localPath

        expandedDirs.clear()
        refreshFileTree()
        updateStoragePermissionBanner()

        val lastFile = prefs.lastOpenedFilePath?.let { File(it) }
            ?.takeIf { it.exists() && it.isFile && it.absolutePath.startsWith(ws.rootDir.absolutePath) }
        val firstFile = lastFile ?: workspaceStore.listAllFiles(ws.rootDir, maxFiles = 1).firstOrNull()?.first
        if (firstFile != null) {
            openFile(firstFile)
        } else {
            val starter = File(ws.rootDir, "notes.md").apply { if (!exists()) writeText("# ${ws.name}\n\n") }
            refreshFileTree()
            openFile(starter)
        }
    }

    private fun refreshFileTree() {
        val nodes = workspaceStore.buildVisibleTree(activeWorkspace.rootDir, expandedDirs)
        fileTreeAdapter.submit(nodes, activeBuffer?.path)
    }

    private fun refreshTabs() {
        openTabsAdapter.submit(openBuffers.toList(), activeBuffer?.path)
    }

    private fun showWorkspaceSwitcher() {
        workspaces = workspaceStore.loadWorkspaces()
        val labels = workspaces.map { ws ->
            val badge = if (ws.isCloudSynced) " [Dropbox]" else " [Local]"
            "${ws.name}$badge\n${ws.localPath}"
        } + listOf(
            "+ Add Local Folder Workspace...",
            "+ Link Dropbox Folder...",
            "Manage / Delete Workspaces..."
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("Workspaces")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < workspaces.size -> switchWorkspace(workspaces[which])
                    which == workspaces.size -> promptAddLocalWorkspace()
                    which == workspaces.size + 1 -> binding.btnSync.performClick()
                    else -> showManageWorkspacesDialog()
                }
            }
            .show()
    }

    private fun showManageWorkspacesDialog() {
        workspaces = workspaceStore.loadWorkspaces()
        val labels = workspaces.map { ws ->
            val badge = if (ws.isCloudSynced) " [Dropbox: ${ws.remotePath.orEmpty().ifEmpty { "/" }}]" else " [Local]"
            "${ws.name}$badge\n${ws.localPath}"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Select Workspace to Remove / Clean Up")
            .setItems(labels.toTypedArray()) { _, which ->
                val target = workspaces.getOrNull(which) ?: return@setItems
                showWorkspaceRemovalOptions(target)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showWorkspaceRemovalOptions(target: Workspace) {
        val nested = SafeWorkspaceCleaner.findNestedWorkspaces(target, workspaces)
        val sharedSameDir = nested.any {
            runCatching { it.rootDir.canonicalPath }.getOrDefault(it.localPath) ==
                runCatching { target.rootDir.canonicalPath }.getOrDefault(target.localPath)
        }

        val info = buildString {
            append("Workspace: ${target.name}\n")
            append("Local folder: ${target.localPath}\n")
            if (target.isCloudSynced) {
                append("Remote: Dropbox ${target.remotePath.orEmpty().ifEmpty { "/" }}\n")
            }
            append("\nNothing on Dropbox will be deleted.")
            if (nested.isNotEmpty()) {
                append("\n\nNested workspace(s) detected inside this folder (will be preserved untouched):\n")
                nested.forEach { append("• ${it.name} (${it.localPath})\n") }
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Remove \"${target.name}\"?")
            .setMessage(info)
            .setPositiveButton("Unlink Only (Keep Local Files)") { _, _ ->
                performWorkspaceRemoval(target, deleteLocalFiles = false)
            }
            .setNegativeButton("Cancel", null)

        if (!sharedSameDir) {
            builder.setNeutralButton("Remove & Delete Local Files") { _, _ ->
                confirmLocalWorkspaceCleanup(target, nested)
            }
        }
        builder.show()
    }

    private fun confirmLocalWorkspaceCleanup(target: Workspace, nested: List<Workspace>) {
        val msg = buildString {
            append("Delete local files under:\n${target.localPath}\n\n")
            append("• Files on Dropbox are NOT touched.\n")
            if (nested.isNotEmpty()) {
                append("• Preserved nested workspace(s):\n")
                nested.forEach { append("  - ${it.name}\n") }
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Confirm Local Cleanup")
            .setMessage(msg)
            .setPositiveButton("Delete Local Files") { _, _ ->
                performWorkspaceRemoval(target, deleteLocalFiles = true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performWorkspaceRemoval(target: Workspace, deleteLocalFiles: Boolean) {
        // Cancel any in-flight sync for this workspace first so deletions never propagate remotely
        if (activeWorkspace.id == target.id) {
            syncJob?.cancel()
            isSyncing = false
            syncProgressText = ""
        }
        val otherRoots = workspaces.filter { it.id != target.id }.map { it.rootDir }
        syncDb.clearWorkspace(target.id)
        workspaces = workspaceStore.removeWorkspace(target.id)

        if (!deleteLocalFiles) {
            if (activeWorkspace.id == target.id) {
                openBuffers.clear()
                activeBuffer = null
                switchWorkspace(workspaces.first())
            }
            Toast.makeText(this, "Removed workspace \"${target.name}\" (local files kept)", Toast.LENGTH_SHORT).show()
            return
        }

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                SafeWorkspaceCleaner.deleteWorkspaceFilesPreservingNested(target.rootDir, otherRoots)
            }
            // Close open buffers whose backing file was deleted
            openBuffers.removeAll { !it.file.exists() }
            if (activeBuffer != null && !activeBuffer!!.file.exists()) {
                activeBuffer = null
            }
            if (activeWorkspace.id == target.id) {
                switchWorkspace(workspaces.first())
            } else {
                refreshFileTree()
                refreshTabs()
            }
            val msg = buildString {
                append("Cleaned ${result.deletedFiles} files, ${result.deletedDirs} folders")
                if (result.preservedNestedPaths.isNotEmpty()) {
                    append(" (preserved ${result.preservedNestedPaths.size} nested workspace)")
                }
            }
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun promptAddLocalWorkspace() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, 0)
        }
        val etName = EditText(this).apply { hint = "Workspace Name (e.g. MyProject)" }
        val etPath = EditText(this).apply {
            hint = "Folder path"
            setText(File(Environment.getExternalStorageDirectory(), "Documents/").absolutePath)
        }
        container.addView(etName)
        container.addView(etPath)

        MaterialAlertDialogBuilder(this)
            .setTitle("Add Local Folder Workspace")
            .setView(container)
            .setPositiveButton("Add") { _, _ ->
                val path = etPath.text.toString().trim()
                if (path.isNotBlank()) {
                    val ws = workspaceStore.createLocalWorkspace(etName.text.toString().trim(), path)
                    workspaces = workspaceStore.loadWorkspaces()
                    switchWorkspace(ws)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFileNodeContextMenu(node: FileTreeNode) {
        val actions = mutableListOf("Rename", "Delete")
        if (node.isDirectory) {
            actions.add(0, "New File Here")
            actions.add(1, "New Folder Here")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(node.file.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "New File Here" -> promptCreateEntry(node.file, isFolder = false)
                    "New Folder Here" -> promptCreateEntry(node.file, isFolder = true)
                    "Rename" -> promptRename(node.file)
                    "Delete" -> confirmDelete(node.file)
                }
            }
            .show()
    }

    private fun promptCreateEntry(parentDir: File, isFolder: Boolean) {
        val input = EditText(this).apply {
            hint = if (isFolder) "folder-name" else "filename.md"
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (isFolder) "New Folder" else "New File")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val target = File(parentDir, name)
                if (isFolder) {
                    target.mkdirs()
                    expandedDirs.add(parentDir.absolutePath)
                    refreshFileTree()
                } else {
                    target.parentFile?.mkdirs()
                    if (!target.exists()) target.writeText("")
                    expandedDirs.add(parentDir.absolutePath)
                    refreshFileTree()
                    openFile(target)
                    binding.drawerLayout.closeDrawer(GravityCompat.START)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRename(file: File) {
        val input = EditText(this).apply {
            setText(file.name)
            isSingleLine = true
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty() && newName != file.name) {
                    val dest = File(file.parentFile, newName)
                    if (file.renameTo(dest)) {
                        openBuffers.removeAll { it.path == file.absolutePath }
                        refreshFileTree()
                        if (dest.isFile) openFile(dest)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(file: File) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${file.name}?")
            .setMessage("This deletes the file from disk (and will propagate on next cloud sync).")
            .setPositiveButton("Delete") { _, _ ->
                openBuffers.removeAll { it.path == file.absolutePath }
                file.deleteRecursively()
                if (activeBuffer?.path == file.absolutePath) {
                    activeBuffer = openBuffers.firstOrNull()
                    activeBuffer?.let { activateBuffer(it) }
                }
                refreshFileTree()
                refreshTabs()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ==================== BUFFER / FILE MANAGEMENT ====================

    private fun openRelativeOrAbsolutePath(rawPath: String) {
        val target = if (rawPath.startsWith("/")) File(rawPath) else File(activeWorkspace.rootDir, rawPath)
        if (!target.exists()) {
            target.parentFile?.mkdirs()
            target.writeText("")
            refreshFileTree()
        }
        openFile(target)
    }

    private fun openFile(file: File, initialCursor: VimPos? = null) {
        if (!file.isFile) return
        // Snapshot current editor content into previous active buffer
        snapshotActiveBuffer()

        val existing = openBuffers.firstOrNull { it.path == file.absolutePath }
        val buffer = if (existing != null) {
            if (initialCursor != null) existing.cursor = initialCursor
            existing
        } else {
            val content = runCatching { file.readText() }.getOrElse {
                Toast.makeText(this, "Could not read ${file.name}: ${it.message}", Toast.LENGTH_SHORT).show()
                return
            }
            OpenBuffer(file = file, content = content, dirty = false, cursor = initialCursor ?: VimPos(0, 0)).also {
                openBuffers.add(it)
            }
        }
        activateBuffer(buffer)
    }

    private fun activateBuffer(buffer: OpenBuffer) {
        if (activeBuffer != null && activeBuffer !== buffer) {
            snapshotActiveBuffer()
        }
        activeBuffer = buffer
        prefs.lastOpenedFilePath = buffer.path

        binding.editor.setEditorLanguage(TextMateSetup.languageForFileName(buffer.name))
        binding.editor.loadDocumentText(buffer.content, buffer.cursor)
        refreshTabs()
        refreshFileTree()
    }

    private fun snapshotActiveBuffer() {
        val current = activeBuffer ?: return
        current.content = binding.editor.text.toString()
        current.cursor = binding.editor.vimState.cursor
    }

    private fun saveActiveBuffer() {
        val current = activeBuffer ?: return
        snapshotActiveBuffer()
        runCatching {
            current.file.parentFile?.mkdirs()
            current.file.writeText(current.content)
            current.dirty = false
            refreshTabs()
            binding.tvVimStatus.text = "\"${current.name}\" written"
            if (activeWorkspace.isCloudSynced && dropboxProvider.isAuthenticated()) {
                triggerSync(debounced = true)
            }
        }.onFailure { err ->
            Toast.makeText(this, "Save failed: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveActiveBufferAs(rawPath: String) {
        val target = if (rawPath.startsWith("/")) File(rawPath) else File(activeWorkspace.rootDir, rawPath)
        val textToWrite = binding.editor.text.toString()
        runCatching {
            target.parentFile?.mkdirs()
            target.writeText(textToWrite)
            refreshFileTree()
            openFile(target, binding.editor.vimState.cursor)
            binding.tvVimStatus.text = "\"${target.name}\" written"
            if (activeWorkspace.isCloudSynced && dropboxProvider.isAuthenticated()) {
                triggerSync(debounced = true)
            }
        }.onFailure { err ->
            Toast.makeText(this, "Save as failed: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun cycleBuffer(delta: Int) {
        if (openBuffers.size <= 1) return
        val idx = openBuffers.indexOfFirst { it.path == activeBuffer?.path }.coerceAtLeast(0)
        val nextIdx = (idx + delta).mod(openBuffers.size)
        activateBuffer(openBuffers[nextIdx])
        binding.rvOpenTabs.scrollToPosition(nextIdx)
    }

    private fun showOpenBuffersDialog() {
        if (openBuffers.isEmpty()) {
            Toast.makeText(this, "No open buffers", Toast.LENGTH_SHORT).show()
            return
        }
        val items = openBuffers.mapIndexed { i, b ->
            val mark = if (b.path == activeBuffer?.path) "%" else " "
            val dirty = if (b.dirty) " [+]" else ""
            "${i + 1} $mark ${b.name}$dirty"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Buffers (:ls)")
            .setItems(items) { _, which ->
                openBuffers.getOrNull(which)?.let { activateBuffer(it) }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun closeActiveBuffer(force: Boolean) {
        val current = activeBuffer ?: return
        closeBuffer(current, force)
    }

    private fun closeBuffer(buf: OpenBuffer, force: Boolean) {
        if (buf.dirty && !force) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Unsaved Changes")
                .setMessage("Save ${buf.name} before closing?")
                .setPositiveButton("Save") { _, _ ->
                    if (activeBuffer === buf) saveActiveBuffer()
                    closeBuffer(buf, force = true)
                }
                .setNegativeButton("Discard") { _, _ -> closeBuffer(buf, force = true) }
                .setNeutralButton("Cancel", null)
                .show()
            return
        }
        val idx = openBuffers.indexOf(buf)
        if (idx >= 0) openBuffers.removeAt(idx)
        if (activeBuffer === buf) {
            val next = openBuffers.getOrNull(idx.coerceAtMost(openBuffers.lastIndex))
            activeBuffer = null
            if (next != null) {
                activateBuffer(next)
            } else {
                binding.editor.loadDocumentText("")
                refreshTabs()
                refreshFileTree()
            }
        } else {
            refreshTabs()
        }
    }

    // ==================== VIM STATUS BAR & EXTRA-KEYS BAR ====================

    private fun renderVimStatusBar(st: VimUiState) {
        binding.tvVimMode.text = st.mode.displayName
        val theme = activeTheme()
        val pillColor = when (st.mode) {
            VimMode.NORMAL -> theme.accent
            VimMode.INSERT -> theme.green
            VimMode.VISUAL_CHAR, VimMode.VISUAL_LINE, VimMode.VISUAL_BLOCK -> theme.mauve
            VimMode.REPLACE -> theme.red
            VimMode.COMMAND, VimMode.SEARCH_FORWARD, VimMode.SEARCH_BACKWARD -> theme.peach
        }
        (binding.tvVimMode.background.mutate() as? GradientDrawable)?.setColor(pillColor)
        binding.tvVimMode.setTextColor(theme.onAccent)

        val recPrefix = st.recordingMacro?.let { "recording @$it  " }.orEmpty()
        val statusText = when {
            st.commandPrefix.isNotEmpty() -> "${st.commandPrefix}${st.commandText}▌"
            st.statusMessage.isNotEmpty() -> recPrefix + st.statusMessage
            else -> {
                val filePart = activeBuffer?.let { if (it.dirty) "${it.name} [+]" else it.name } ?: "[No File]"
                val syncPart = when {
                    isSyncing && syncProgressText.isNotBlank() -> "  ↻ $syncProgressText"
                    isSyncing -> "  ↻ syncing..."
                    lastSyncSummary.isNotBlank() && activeWorkspace.isCloudSynced -> "  $lastSyncSummary"
                    else -> ""
                }
                recPrefix + filePart + syncPart
            }
        }
        binding.tvVimStatus.text = statusText
        binding.tvVimPending.text = st.pendingKeys
        binding.tvVimPos.text = "${st.cursor.line + 1}:${st.cursor.col + 1}"
    }

    private fun setupExtraKeysBar() {
        attachTooltip(binding.keyEsc, "Escape — return to Normal mode")
        attachTooltip(binding.keyCtrl, "Sticky Ctrl — tap before next key (e.g. Ctrl + d)")

        binding.keyEsc.setOnClickListener {
            binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.ESCAPE))
        }
        binding.keyCtrl.setOnClickListener {
            val armed = !binding.editor.ctrlStickyArmed
            binding.editor.ctrlStickyArmed = armed
            binding.keyCtrl.isSelected = armed
            styleKeycap(binding.keyCtrl, activeTheme(), selected = armed)
        }

        data class ExtraKeySpec(val label: String, val tooltip: String, val action: () -> Unit)

        val keys = listOf(
            ExtraKeySpec("TAB", "Insert Tab / indent (Ctrl+Tab switches tab)") {
                val ctrl = binding.editor.ctrlStickyArmed
                if (ctrl) {
                    binding.editor.ctrlStickyArmed = false
                    binding.keyCtrl.isSelected = false
                    styleKeycap(binding.keyCtrl, activeTheme(), selected = false)
                }
                binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.TAB, ctrl = ctrl))
            },
            ExtraKeySpec(":", "Ex command line (:w, :q, :s, :sort)") { binding.editor.dispatchVimKey(VimKey.CharKey(':')) },
            ExtraKeySpec("/", "Search forward") { binding.editor.dispatchVimKey(VimKey.CharKey('/')) },
            ExtraKeySpec("←", "Move cursor left") { binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.LEFT)) },
            ExtraKeySpec("↓", "Move cursor down / next history") { binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.DOWN)) },
            ExtraKeySpec("↑", "Move cursor up / previous history") { binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.UP)) },
            ExtraKeySpec("→", "Move cursor right") { binding.editor.dispatchVimKey(VimKey.Special(SpecialKey.RIGHT)) },
            ExtraKeySpec("C-v", "Visual Block mode (Ctrl-v)") { binding.editor.dispatchVimKey(VimKey.CharKey('v', ctrl = true)) },
            ExtraKeySpec("C-r", "Redo (Normal) / Paste register (Insert)") { binding.editor.dispatchVimKey(VimKey.CharKey('r', ctrl = true)) },
            ExtraKeySpec("-", "Minus / previous line non-blank") { binding.editor.dispatchVimKey(VimKey.CharKey('-')) },
            ExtraKeySpec("_", "Underscore / current line non-blank") { binding.editor.dispatchVimKey(VimKey.CharKey('_')) },
            ExtraKeySpec("|", "Pipe character") { binding.editor.dispatchVimKey(VimKey.CharKey('|')) },
            ExtraKeySpec("{", "Previous paragraph / open brace") { binding.editor.dispatchVimKey(VimKey.CharKey('{')) },
            ExtraKeySpec("}", "Next paragraph / close brace") { binding.editor.dispatchVimKey(VimKey.CharKey('}')) },
            ExtraKeySpec("(", "Previous sentence / open paren") { binding.editor.dispatchVimKey(VimKey.CharKey('(')) },
            ExtraKeySpec(")", "Next sentence / close paren") { binding.editor.dispatchVimKey(VimKey.CharKey(')')) },
            ExtraKeySpec("\"", "Select register (e.g. \"a, \"+, \"_)") { binding.editor.dispatchVimKey(VimKey.CharKey('"')) },
            ExtraKeySpec("+", "System clipboard register (use after \")") { binding.editor.dispatchVimKey(VimKey.CharKey('+')) },
            ExtraKeySpec("'", "Jump to mark line (e.g. 'a, '')") { binding.editor.dispatchVimKey(VimKey.CharKey('\'')) },
            ExtraKeySpec("$", "End of line") { binding.editor.dispatchVimKey(VimKey.CharKey('$')) },
            ExtraKeySpec("^", "First non-blank character on line") { binding.editor.dispatchVimKey(VimKey.CharKey('^')) },
            ExtraKeySpec("%", "Jump to matching bracket") { binding.editor.dispatchVimKey(VimKey.CharKey('%')) },
            ExtraKeySpec("*", "Search word under cursor") { binding.editor.dispatchVimKey(VimKey.CharKey('*')) },
            ExtraKeySpec("~", "Toggle character case") { binding.editor.dispatchVimKey(VimKey.CharKey('~')) }
        )

        val dp = resources.displayMetrics.density
        val theme = activeTheme()
        val container = binding.extraKeysScrollContainer
        container.removeAllViews()
        for (spec in keys) {
            val btn = TextView(this).apply {
                text = spec.label
                textSize = 12f
                gravity = Gravity.CENTER
                styleKeycap(this, theme)
                typeface = Typeface.MONOSPACE
                val lp = LinearLayout.LayoutParams((38 * dp).toInt(), (32 * dp).toInt()).apply {
                    marginEnd = (4 * dp).toInt()
                }
                layoutParams = lp
                setOnClickListener { spec.action() }
            }
            attachTooltip(btn, spec.tooltip)
            container.addView(btn)
        }
    }

    // ==================== CLOUD SYNC & STORAGE ACCESS ====================

    private fun handleOAuthIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme == "vimo" && uri.host == "oauth" && uri.path?.startsWith("/dropbox") == true) {
            val code = uri.getQueryParameter("code")
            val err = uri.getQueryParameter("error_description") ?: uri.getQueryParameter("error")
            if (err != null) {
                Toast.makeText(this, "Dropbox sign-in cancelled: $err", Toast.LENGTH_LONG).show()
                return
            }
            if (!code.isNullOrBlank()) {
                Toast.makeText(this, "Completing Dropbox sign-in...", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    runCatching { dropboxProvider.completeAuthFromCode(code) }
                        .onSuccess {
                            Toast.makeText(this@MainActivity, "Dropbox connected! Pick a folder in Sync.", Toast.LENGTH_LONG).show()
                            binding.btnSync.performClick()
                        }
                        .onFailure { ex ->
                            Toast.makeText(this@MainActivity, "Dropbox auth error: ${ex.message}", Toast.LENGTH_LONG).show()
                        }
                }
            }
        }
    }

    private fun triggerSync(debounced: Boolean) {
        if (!activeWorkspace.isCloudSynced || !dropboxProvider.isAuthenticated()) return
        syncJob?.cancel()
        syncJob = lifecycleScope.launch {
            if (debounced) delay(1200L)
            isSyncing = true
            syncProgressText = "checking..."
            renderVimStatusBar(binding.editor.vimState)
            val filter = SyncFilter(
                maxFileSizeBytes = prefs.syncMaxFileSizeMb.toLong() * 1024L * 1024L,
                skipBinaryFiles = prefs.syncSkipBinaryFiles
            )
            val report = syncEngine.syncWorkspace(activeWorkspace, filter) { progress ->
                runOnUiThread {
                    syncProgressText = progress
                    renderVimStatusBar(binding.editor.vimState)
                }
            }
            isSyncing = false
            syncProgressText = ""
            lastSyncSummary = report.summary()
            refreshFileTree()
            // Reload active buffer cleanly if remote updated it and it is not dirty
            activeBuffer?.let { buf ->
                if (!buf.dirty && buf.file.exists()) {
                    val diskText = runCatching { buf.file.readText() }.getOrNull()
                    if (diskText != null && diskText != buf.content) {
                        buf.content = diskText
                        binding.editor.loadDocumentText(diskText, buf.cursor)
                    }
                }
            }
            renderVimStatusBar(binding.editor.vimState)
            if (report.error != null || report.conflicts > 0) {
                Toast.makeText(this@MainActivity, lastSyncSummary, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateStoragePermissionBanner() {
        val needs = !workspaceStore.hasAllFilesAccess()
        binding.btnGrantStorage.visibility = if (needs) View.VISIBLE else View.GONE
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }
}
