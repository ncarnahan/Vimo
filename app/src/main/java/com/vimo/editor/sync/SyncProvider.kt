package com.vimo.editor.sync

import java.io.File

data class RemoteEntry(
    val relativePath: String, // relative to synced root, using '/'
    val isFolder: Boolean,
    val isDeleted: Boolean,
    val rev: String?,
    val contentHash: String?,
    val size: Long = 0L
)

data class RemoteChangePage(
    val entries: List<RemoteEntry>,
    val nextCursor: String
)

data class RemoteFolder(
    val name: String,
    val path: String
)

data class UploadedMeta(
    val rev: String?,
    val contentHash: String?
)

data class SyncReport(
    val downloaded: Int = 0,
    val uploaded: Int = 0,
    val deletedLocal: Int = 0,
    val deletedRemote: Int = 0,
    val conflicts: Int = 0,
    val skipped: Int = 0,
    val error: String? = null
) {
    fun summary(): String {
        if (error != null) return "Sync error: $error"
        val parts = mutableListOf<String>()
        if (downloaded > 0) parts.add("↓$downloaded")
        if (uploaded > 0) parts.add("↑$uploaded")
        if (deletedLocal > 0 || deletedRemote > 0) parts.add("✕${deletedLocal + deletedRemote}")
        if (conflicts > 0) parts.add("⚠ $conflicts conflict${if (conflicts == 1) "" else "s"}")
        if (skipped > 0) parts.add("⏭$skipped")
        return if (parts.isEmpty()) "Synced (up to date)" else "Synced: ${parts.joinToString(" ")}"
    }
}

/**
 * Provider-agnostic cloud folder sync contract.
 * Implemented by DropboxSyncProvider in v1; GoogleDriveSyncProvider plugs in cleanly for v2.
 */
interface SyncProvider {
    val providerId: String
    val displayName: String

    fun isConfigured(): Boolean
    fun isAuthenticated(): Boolean
    fun buildAuthorizeUrl(): String
    suspend fun completeAuthFromCode(code: String)
    fun disconnect()

    suspend fun listRemoteFolders(parentPath: String = ""): List<RemoteFolder>
    suspend fun fetchChanges(remoteRootPath: String, cursor: String?): RemoteChangePage
    suspend fun downloadFile(remoteRootPath: String, relativePath: String, destination: File)
    suspend fun uploadFile(remoteRootPath: String, relativePath: String, source: File): UploadedMeta
    suspend fun deleteRemote(remoteRootPath: String, relativePath: String)
    fun computeLocalContentHash(file: File): String
}
