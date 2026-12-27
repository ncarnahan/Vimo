package com.vimo.editor.workspace

import android.content.Context
import android.os.Build
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class WorkspaceStore(private val context: Context) {

    private val storeFile = File(context.filesDir, "workspaces.json")

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun defaultBaseDirectory(): File {
        val dir = if (hasAllFilesAccess()) {
            File(Environment.getExternalStorageDirectory(), "Documents/Vimo")
        } else {
            File(context.filesDir, "Vimo")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun loadWorkspaces(): MutableList<Workspace> {
        val list = mutableListOf<Workspace>()
        if (storeFile.exists()) {
            runCatching {
                val arr = JSONArray(storeFile.readText())
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(
                        Workspace(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            localPath = obj.getString("localPath"),
                            syncProviderId = obj.optString("syncProviderId", "").ifBlank { null },
                            remotePath = if (obj.has("remotePath") && !obj.isNull("remotePath")) obj.getString("remotePath") else null
                        )
                    )
                }
            }
        }
        if (list.isEmpty()) {
            val defaultRoot = defaultBaseDirectory()
            ensureWelcomeFile(defaultRoot)
            val ws = Workspace(
                id = "default-local",
                name = "Notes",
                localPath = defaultRoot.absolutePath
            )
            list.add(ws)
            saveWorkspaces(list)
        }
        return list
    }

    fun saveWorkspaces(workspaces: List<Workspace>) {
        val arr = JSONArray()
        for (ws in workspaces) {
            val obj = JSONObject().apply {
                put("id", ws.id)
                put("name", ws.name)
                put("localPath", ws.localPath)
                if (ws.syncProviderId != null) put("syncProviderId", ws.syncProviderId)
                if (ws.remotePath != null) put("remotePath", ws.remotePath)
            }
            arr.put(obj)
        }
        storeFile.writeText(arr.toString(2))
    }

    fun addOrUpdateWorkspace(workspace: Workspace): List<Workspace> {
        val list = loadWorkspaces()
        val idx = list.indexOfFirst { it.id == workspace.id }
        if (idx >= 0) list[idx] = workspace else list.add(workspace)
        File(workspace.localPath).mkdirs()
        saveWorkspaces(list)
        return list
    }

    fun removeWorkspace(workspaceId: String): MutableList<Workspace> {
        val list = loadWorkspaces()
        list.removeAll { it.id == workspaceId }
        saveWorkspaces(list)
        return loadWorkspaces() // Ensures default local workspace exists if list became empty
    }

    fun createLocalWorkspace(name: String, path: String): Workspace {
        val dir = File(path).apply { mkdirs() }
        val ws = Workspace(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { dir.name },
            localPath = dir.absolutePath
        )
        addOrUpdateWorkspace(ws)
        return ws
    }

    fun createSyncedWorkspace(name: String, providerId: String, remotePath: String, localPath: String): Workspace {
        val dir = File(localPath).apply { mkdirs() }
        val ws = Workspace(
            id = UUID.randomUUID().toString(),
            name = name,
            localPath = dir.absolutePath,
            syncProviderId = providerId,
            remotePath = remotePath
        )
        addOrUpdateWorkspace(ws)
        return ws
    }

    fun buildVisibleTree(root: File, expandedPaths: Set<String>): List<FileTreeNode> {
        if (!root.exists()) root.mkdirs()
        val result = mutableListOf<FileTreeNode>()
        fun walk(dir: File, depth: Int) {
            val children = dir.listFiles()
                ?.filter { !it.name.equals(".git", ignoreCase = true) && !it.name.startsWith(".vimo") }
                ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                ?: return
            for (child in children) {
                val rel = child.relativeTo(root).path
                val expanded = child.isDirectory && child.absolutePath in expandedPaths
                result.add(
                    FileTreeNode(
                        file = child,
                        relativePath = rel,
                        depth = depth,
                        isDirectory = child.isDirectory,
                        isExpanded = expanded
                    )
                )
                if (expanded) {
                    walk(child, depth + 1)
                }
            }
        }
        walk(root, 0)
        return result
    }

    fun listAllFiles(root: File, maxFiles: Int = 5000): List<Pair<File, String>> {
        if (!root.exists()) return emptyList()
        val result = mutableListOf<Pair<File, String>>()
        fun walk(dir: File) {
            if (result.size >= maxFiles) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (result.size >= maxFiles) return
                if (child.name == ".git" || child.name == "build" || child.name == "node_modules" || child.name.startsWith(".vimo")) {
                    continue
                }
                if (child.isDirectory) {
                    walk(child)
                } else {
                    result.add(child to child.relativeTo(root).path)
                }
            }
        }
        walk(root)
        return result.sortedBy { it.second.lowercase() }
    }

    fun grepWorkspace(
        root: File,
        query: String,
        useRegex: Boolean = false,
        ignoreCase: Boolean = true,
        maxResults: Int = 300
    ): List<GrepResult> {
        if (query.isBlank() || !root.exists()) return emptyList()
        val regex = if (useRegex) {
            runCatching {
                if (ignoreCase) Regex(query, RegexOption.IGNORE_CASE) else Regex(query)
            }.getOrNull() ?: return emptyList()
        } else {
            val escaped = Regex.escape(query)
            if (ignoreCase) Regex(escaped, RegexOption.IGNORE_CASE) else Regex(escaped)
        }

        val matches = mutableListOf<GrepResult>()
        val files = listAllFiles(root)
        for ((file, relPath) in files) {
            if (matches.size >= maxResults) break
            if (file.length() > 2L * 1024L * 1024L) continue
            if (isLikelyBinary(file)) continue
            runCatching {
                file.bufferedReader().useLines { lines ->
                    var lineNum = 0
                    for (line in lines) {
                        lineNum++
                        if (regex.containsMatchIn(line)) {
                            matches.add(
                                GrepResult(
                                    file = file,
                                    relativePath = relPath,
                                    lineNumber = lineNum,
                                    linePreview = line.trim().take(120)
                                )
                            )
                            if (matches.size >= maxResults) break
                        }
                    }
                }
            }
        }
        return matches
    }

    private fun isLikelyBinary(file: File): Boolean {
        val binaryExts = setOf("png", "jpg", "jpeg", "gif", "webp", "pdf", "zip", "jar", "apk", "so", "bin", "mp3", "mp4", "ttf", "otf", "woff", "woff2", "db")
        if (file.extension.lowercase() in binaryExts) return true
        return runCatching {
            val buf = ByteArray(512)
            val read = file.inputStream().use { it.read(buf) }
            for (i in 0 until read) {
                if (buf[i].toInt() == 0) return true
            }
            false
        }.getOrDefault(true)
    }

    private fun ensureWelcomeFile(dir: File) {
        val welcome = File(dir, "welcome.md")
        if (!welcome.exists()) {
            welcome.writeText(
                """
                # Welcome to Vimo

                A fast native Android text & code editor with built-in Vim emulation and offline-first cloud sync.

                ## Quick Vim Reference
                - **Modes:** `i`/`a`/`o` (Insert), `v` (Visual), `V` (Visual Line), `Ctrl-v` (Visual Block), `:` (Ex), `/` (Search)
                - **Escape:** Tap `ESC` on the bar, or type `jk` quickly in Insert mode
                - **Operators + Text Objects:** `ciw`, `da"`, `yi(`, `dd`, `yy`, `p`, `u`, `Ctrl-r`, `.`
                - **Ex Commands:** `:w`, `:q`, `:wq`, `:e <file>`, `:<line>`, `:%s/old/new/g`, `:noh`, `:set nornu`

                ## Storage & Cloud Sync
                - Workspaces live on `/sdcard/Documents/Vimo` (accessible from Termux too) when All Files Access is granted.
                - Open the **Sync** button in the top bar to link a **Dropbox** folder with OAuth2 PKCE.
                """.trimIndent() + "\n"
            )
        }
    }
}
