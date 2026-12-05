package me.rerere.rikkahub.data.sync

import java.io.File
import java.nio.file.Files
import me.rerere.rikkahub.data.files.FileFolders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The assistant's own notes (`~` = files/workspace) were in no backup; they ride the archive now. */
class BackupAgentHomeTest {

    @Test
    fun `the agent home is archived as a tree`() {
        assertTrue(FileFolders.AGENT_HOME in ARCHIVED_FILE_FOLDERS)
        assertTrue(FileFolders.AGENT_HOME in NESTED_ARCHIVED_FOLDERS)
        assertTrue(isAttachment("workspace/notes.md"))
        assertTrue("subfolders restore too", isAttachment("workspace/learnings/ERRORS.md"))
    }

    @Test
    fun `flat folders still refuse subfolders and traversal is refused`() {
        assertFalse(runCatching { isAttachment("upload/a/b.png") }.getOrDefault(false))
        val root = Files.createTempDirectory("home").toFile()
        assertTrue(runCatching { PendingRestore.resolveInside(root, "workspace/../../escape.md") }.isFailure)
        assertEquals(
            File(root, "workspace/learnings/ERRORS.md").canonicalFile,
            PendingRestore.resolveInside(root, "workspace/learnings/ERRORS.md").canonicalFile,
        )
    }
}
