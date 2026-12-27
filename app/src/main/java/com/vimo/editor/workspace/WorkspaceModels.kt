package com.vimo.editor.workspace

import com.vimo.vimcore.VimPos
import java.io.File

data class Workspace(
    val id: String,
    val name: String,
    val localPath: String,
    val syncProviderId: String? = null, // e.g. "dropbox" (future: "gdrive")
    val remotePath: String? = null      // e.g. "/Notes"
) {
    val rootDir: File get() = File(localPath)
    val isCloudSynced: Boolean get() = !syncProviderId.isNullOrBlank() && remotePath != null
}

data class FileTreeNode(
    val file: File,
    val relativePath: String,
    val depth: Int,
    val isDirectory: Boolean,
    val isExpanded: Boolean = false
)

data class OpenBuffer(
    val file: File,
    var content: String,
    var dirty: Boolean = false,
    var cursor: VimPos = VimPos(0, 0)
) {
    val name: String get() = file.name
    val path: String get() = file.absolutePath
}

data class GrepResult(
    val file: File,
    val relativePath: String,
    val lineNumber: Int, // 1-based
    val linePreview: String
)
