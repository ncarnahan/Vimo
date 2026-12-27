package com.vimo.editor.workspace

import java.io.File

data class WorkspaceCleanupResult(
    val deletedFiles: Int,
    val deletedDirs: Int,
    val preservedNestedPaths: List<String>,
    val skippedBecauseSharedRoot: Boolean = false
)

/**
 * Safely deletes local files for a removed workspace while strictly preserving
 * any nested (or identical-path) child workspaces and their ancestor directories.
 */
object SafeWorkspaceCleaner {

    fun findNestedWorkspaces(target: Workspace, allWorkspaces: List<Workspace>): List<Workspace> {
        val targetCanon = canonicalPath(target.rootDir)
        return allWorkspaces.filter { other ->
            if (other.id == target.id) return@filter false
            val otherCanon = canonicalPath(other.rootDir)
            otherCanon == targetCanon || isStrictSubpath(otherCanon, targetCanon)
        }
    }

    fun deleteWorkspaceFilesPreservingNested(
        targetRoot: File,
        otherWorkspaceRoots: List<File>
    ): WorkspaceCleanupResult {
        if (!targetRoot.exists()) {
            return WorkspaceCleanupResult(0, 0, emptyList())
        }
        val targetCanon = canonicalPath(targetRoot)
        val otherCanons = otherWorkspaceRoots.map { canonicalPath(it) }

        // If another workspace shares the exact same root directory, never delete local files
        if (otherCanons.any { it == targetCanon }) {
            return WorkspaceCleanupResult(0, 0, listOf(targetCanon), skippedBecauseSharedRoot = true)
        }

        val protectedSubtrees = otherCanons.filter { isStrictSubpath(it, targetCanon) }
        var deletedFiles = 0
        var deletedDirs = 0

        fun walkAndClean(node: File): Boolean {
            val nodeCanon = canonicalPath(node)

            // 1. Inside or equal to a protected nested workspace -> preserve completely!
            if (protectedSubtrees.any { nodeCanon == it || isStrictSubpath(nodeCanon, it) }) {
                return false
            }

            if (node.isFile || isSymlink(node)) {
                return if (node.delete()) {
                    deletedFiles++
                    true
                } else false
            }

            // 2. Directory: recurse into children first
            val children = node.listFiles() ?: emptyArray()
            var allChildrenDeleted = true
            for (child in children) {
                if (!walkAndClean(child)) {
                    allChildrenDeleted = false
                }
            }

            // 3. If this directory is an ancestor of a protected nested workspace, keep it!
            val isAncestorOfProtected = protectedSubtrees.any { isStrictSubpath(it, nodeCanon) }
            if (isAncestorOfProtected || !allChildrenDeleted) {
                return false
            }

            return if (node.delete()) {
                deletedDirs++
                true
            } else false
        }

        walkAndClean(targetRoot)
        return WorkspaceCleanupResult(
            deletedFiles = deletedFiles,
            deletedDirs = deletedDirs,
            preservedNestedPaths = protectedSubtrees
        )
    }

    private fun canonicalPath(file: File): String =
        runCatching { file.canonicalPath }.getOrElse { file.absolutePath }.trimEnd(File.separatorChar)

    private fun isStrictSubpath(child: String, parent: String): Boolean =
        child.startsWith("$parent${File.separatorChar}")

    private fun isSymlink(file: File): Boolean =
        runCatching {
            val canonParent = file.parentFile?.canonicalFile ?: return@runCatching false
            val fileInCanonParent = File(canonParent, file.name)
            fileInCanonParent.canonicalFile != fileInCanonParent.absoluteFile
        }.getOrDefault(false)
}
