package com.vimo.editor.sync

import com.vimo.editor.workspace.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SyncFilter(
    val maxFileSizeBytes: Long = 0L, // 0 = unlimited
    val skipBinaryFiles: Boolean = false
)

class WorkspaceSyncEngine(
    private val db: SyncStateDb,
    private val providers: Map<String, SyncProvider>
) {

    fun providerFor(workspace: Workspace): SyncProvider? =
        workspace.syncProviderId?.let { providers[it] }

    suspend fun syncWorkspace(
        workspace: Workspace,
        filter: SyncFilter = SyncFilter(),
        onProgress: ((String) -> Unit)? = null
    ): SyncReport = withContext(Dispatchers.IO) {
        val provider = providerFor(workspace)
            ?: return@withContext SyncReport(error = "No sync provider configured")
        val remoteRoot = workspace.remotePath
            ?: return@withContext SyncReport(error = "Missing remote folder path")
        if (!provider.isAuthenticated()) {
            return@withContext SyncReport(error = "${provider.displayName} not connected")
        }

        val localRoot = workspace.rootDir.apply { mkdirs() }
        var downloaded = 0
        var uploaded = 0
        var deletedLocal = 0
        var deletedRemote = 0
        var conflicts = 0
        var skipped = 0

        try {
            onProgress?.invoke("checking changes...")
            val prevRecords = db.getAllRecords(workspace.id).toMutableMap()
            val prevCursor = db.getCursor(workspace.id)

            // 1. Fetch remote changes (full snapshot if first sync, incremental delta thereafter)
            val page = provider.fetchChanges(remoteRoot, prevCursor)
            val remoteDeltaByPath = linkedMapOf<String, RemoteEntry>()
            for (entry in page.entries) {
                remoteDeltaByPath[entry.relativePath] = entry
            }

            // 2. Scan current local files
            val localFiles = scanLocalFiles(localRoot)

            // 3. Apply remote delta first (with 3-way conflict check)
            val handledPaths = mutableSetOf<String>()
            val totalRemoteFiles = remoteDeltaByPath.values.count { !it.isFolder && !shouldIgnore(it.relativePath) }
            var processedRemote = 0
            for ((rel, remote) in remoteDeltaByPath) {
                if (shouldIgnore(rel)) continue
                val localFile = File(localRoot, rel)
                if (remote.isFolder) {
                    if (!remote.isDeleted) localFile.mkdirs()
                    continue
                }
                if (!remote.isDeleted && shouldFilterOut(rel, remote.size, filter)) {
                    handledPaths.add(rel)
                    skipped++
                    continue
                }

                processedRemote++
                handledPaths.add(rel)
                val baseline = prevRecords[rel]
                val localExists = localFile.exists() && localFile.isFile
                val localHash = if (localExists) provider.computeLocalContentHash(localFile) else null
                val localChanged = when {
                    baseline == null -> localExists
                    !localExists -> true
                    else -> localHash != baseline.contentHash
                }

                if (remote.isDeleted) {
                    if (localExists && !localChanged) {
                        localFile.delete()
                        db.deleteRecord(workspace.id, rel)
                        prevRecords.remove(rel)
                        deletedLocal++
                    } else if (localExists && localChanged) {
                        onProgress?.invoke("↑ $rel")
                        val meta = provider.uploadFile(remoteRoot, rel, localFile)
                        val rec = SyncedFileRecord(workspace.id, rel, meta.contentHash ?: localHash!!, meta.rev, localFile.lastModified())
                        db.upsertRecord(rec)
                        prevRecords[rel] = rec
                        uploaded++
                    } else {
                        db.deleteRecord(workspace.id, rel)
                        prevRecords.remove(rel)
                    }
                    continue
                }

                val remoteHash = remote.contentHash
                if (localExists && localHash != null && remoteHash != null && localHash == remoteHash) {
                    val rec = SyncedFileRecord(workspace.id, rel, localHash, remote.rev, localFile.lastModified())
                    db.upsertRecord(rec)
                    prevRecords[rel] = rec
                    continue
                }

                val remoteChanged = baseline == null || (remoteHash != null && remoteHash != baseline.contentHash)

                when {
                    !localExists -> {
                        onProgress?.invoke("↓ $processedRemote/$totalRemoteFiles ${localFile.name}")
                        provider.downloadFile(remoteRoot, rel, localFile)
                        val newHash = remoteHash ?: provider.computeLocalContentHash(localFile)
                        val rec = SyncedFileRecord(workspace.id, rel, newHash, remote.rev, localFile.lastModified())
                        db.upsertRecord(rec)
                        prevRecords[rel] = rec
                        downloaded++
                    }
                    localChanged && remoteChanged -> {
                        onProgress?.invoke("⚠ conflict ${localFile.name}")
                        val conflictFile = buildConflictFile(localFile)
                        provider.downloadFile(remoteRoot, rel, conflictFile)
                        val meta = provider.uploadFile(remoteRoot, rel, localFile)
                        val rec = SyncedFileRecord(workspace.id, rel, meta.contentHash ?: localHash!!, meta.rev, localFile.lastModified())
                        db.upsertRecord(rec)
                        prevRecords[rel] = rec
                        conflicts++
                        uploaded++
                    }
                    remoteChanged && !localChanged -> {
                        onProgress?.invoke("↓ $processedRemote/$totalRemoteFiles ${localFile.name}")
                        provider.downloadFile(remoteRoot, rel, localFile)
                        val newHash = remoteHash ?: provider.computeLocalContentHash(localFile)
                        val rec = SyncedFileRecord(workspace.id, rel, newHash, remote.rev, localFile.lastModified())
                        db.upsertRecord(rec)
                        prevRecords[rel] = rec
                        downloaded++
                    }
                    localChanged && !remoteChanged -> {
                        onProgress?.invoke("↑ ${localFile.name}")
                        val meta = provider.uploadFile(remoteRoot, rel, localFile)
                        val rec = SyncedFileRecord(workspace.id, rel, meta.contentHash ?: localHash!!, meta.rev, localFile.lastModified())
                        db.upsertRecord(rec)
                        prevRecords[rel] = rec
                        uploaded++
                    }
                }
            }

            // 4. Push local additions / edits not in remote delta
            for ((rel, localFile) in localFiles) {
                if (rel in handledPaths || shouldIgnore(rel)) continue
                if (shouldFilterOut(rel, localFile.length(), filter)) {
                    skipped++
                    continue
                }
                val baseline = prevRecords[rel]
                if (baseline != null && localFile.lastModified() == baseline.localMtime) {
                    continue
                }
                val localHash = provider.computeLocalContentHash(localFile)
                if (baseline != null && localHash == baseline.contentHash) {
                    val rec = baseline.copy(localMtime = localFile.lastModified())
                    db.upsertRecord(rec)
                    continue
                }
                onProgress?.invoke("↑ ${localFile.name}")
                val meta = provider.uploadFile(remoteRoot, rel, localFile)
                val rec = SyncedFileRecord(workspace.id, rel, meta.contentHash ?: localHash, meta.rev, localFile.lastModified())
                db.upsertRecord(rec)
                prevRecords[rel] = rec
                uploaded++
            }

            // 5. Propagate local deletions
            val remainingBaselines = prevRecords.keys.toList()
            for (rel in remainingBaselines) {
                if (rel in handledPaths || shouldIgnore(rel)) continue
                val localFile = File(localRoot, rel)
                if (!localFile.exists()) {
                    onProgress?.invoke("✕ $rel")
                    provider.deleteRemote(remoteRoot, rel)
                    db.deleteRecord(workspace.id, rel)
                    deletedRemote++
                }
            }

            if (page.nextCursor.isNotBlank()) {
                db.setCursor(workspace.id, page.nextCursor)
            }

            SyncReport(
                downloaded = downloaded,
                uploaded = uploaded,
                deletedLocal = deletedLocal,
                deletedRemote = deletedRemote,
                conflicts = conflicts,
                skipped = skipped
            )
        } catch (e: Exception) {
            SyncReport(error = e.message ?: e.javaClass.simpleName)
        }
    }

    private fun scanLocalFiles(root: File): Map<String, File> {
        val out = linkedMapOf<String, File>()
        fun walk(dir: File) {
            val children = dir.listFiles() ?: return
            for (c in children) {
                val rel = c.relativeTo(root).path.replace(File.separatorChar, '/')
                if (shouldIgnore(rel)) continue
                if (c.isDirectory) walk(c) else out[rel] = c
            }
        }
        walk(root)
        return out
    }

    private fun shouldIgnore(relPath: String): Boolean {
        val parts = relPath.split('/')
        return parts.any { it == ".git" || it.startsWith(".vimo") || it.endsWith(".vimo_tmp") }
    }

    private fun shouldFilterOut(relPath: String, sizeBytes: Long, filter: SyncFilter): Boolean {
        if (filter.maxFileSizeBytes > 0L && sizeBytes > filter.maxFileSizeBytes) return true
        if (filter.skipBinaryFiles) {
            val ext = relPath.substringAfterLast('.', "").lowercase()
            if (ext in BINARY_EXTENSIONS) return true
        }
        return false
    }

    companion object {
        private val BINARY_EXTENSIONS = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "heic", "avif", "psd", "ai",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "epub",
            "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "apk", "aab", "dmg", "iso",
            "mp3", "wav", "flac", "ogg", "m4a", "aac", "mp4", "mkv", "mov", "avi", "webm",
            "ttf", "otf", "woff", "woff2", "so", "dll", "exe", "bin", "o", "a", "class", "dex", "db", "sqlite"
        )
    }

    private fun buildConflictFile(original: File): File {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
        val name = original.name
        val dot = name.lastIndexOf('.')
        val conflictName = if (dot > 0) {
            "${name.substring(0, dot)} (conflict $stamp)${name.substring(dot)}"
        } else {
            "$name (conflict $stamp)"
        }
        return File(original.parentFile, conflictName)
    }
}
