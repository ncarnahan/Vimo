package com.vimo.editor.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class SafeWorkspaceCleanerTest {

    @Test
    fun deletesOuterFilesWhilePreservingNestedWorkspace() {
        val root = createTempDirectory("vimo_clean_test").toFile()
        try {
            val outer = File(root, "Dropbox").apply { mkdirs() }
            val outerNote = File(outer, "outer.md").apply { writeText("outer") }
            val outerBinDir = File(outer, "assets").apply { mkdirs() }
            val outerBin = File(outerBinDir, "big.png").apply { writeText("png") }

            val nestedParent = File(outer, "projects").apply { mkdirs() }
            val siblingInParent = File(nestedParent, "scratch.txt").apply { writeText("scratch") }
            val nested = File(nestedParent, "notes").apply { mkdirs() }
            val nestedFile = File(nested, "keep.md").apply { writeText("important") }
            val nestedSub = File(nested, "sub").apply { mkdirs() }
            val nestedSubFile = File(nestedSub, "deep.md").apply { writeText("deep") }

            val res = SafeWorkspaceCleaner.deleteWorkspaceFilesPreservingNested(
                targetRoot = outer,
                otherWorkspaceRoots = listOf(nested)
            )

            assertFalse(res.skippedBecauseSharedRoot)
            assertEquals(1, res.preservedNestedPaths.size)
            assertFalse(outerNote.exists())
            assertFalse(outerBin.exists())
            assertFalse(outerBinDir.exists())
            assertFalse(siblingInParent.exists())

            // Nested workspace and all its files + ancestor path MUST survive untouched
            assertTrue(outer.exists())
            assertTrue(nestedParent.exists())
            assertTrue(nested.exists())
            assertTrue(nestedFile.exists())
            assertEquals("important", nestedFile.readText())
            assertTrue(nestedSubFile.exists())
            assertEquals("deep", nestedSubFile.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun refusesDeletionWhenAnotherWorkspaceSharesSameRoot() {
        val root = createTempDirectory("vimo_shared_test").toFile()
        try {
            val shared = File(root, "Shared").apply { mkdirs() }
            val keep = File(shared, "doc.md").apply { writeText("keep") }

            val res = SafeWorkspaceCleaner.deleteWorkspaceFilesPreservingNested(
                targetRoot = shared,
                otherWorkspaceRoots = listOf(shared)
            )

            assertTrue(res.skippedBecauseSharedRoot)
            assertTrue(keep.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
