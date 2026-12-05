package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Workspace file names in backups. Restore refused any name containing "..", so an ordinary file
 * such as "report..final.md" was silently left out; and a name with a backslash (legal in a Linux
 * workspace) made export throw, failing the whole backup over one file.
 */
class BackupWorkspaceNamesTest {

    @Test
    fun `dots inside a name are not traversal`() {
        assertTrue(isWorkspaceEntry(workspaceEntryZipName("w1", "notes/report..final.md")))
        assertTrue(isWorkspaceEntry(workspaceEntryZipName("w1", "v1..2/readme")))
        assertFalse(isWorkspaceEntry(workspaceEntryZipName("w1", "../escape")))
        assertFalse(isWorkspaceEntry(workspaceEntryZipName("w1", "a/./b")))
    }

    @Test
    fun `export skips what restore would refuse instead of failing`() {
        val (archived, skipped) = splitArchivableWorkspaceFiles("w1", listOf("ok.md", "odd\\name.txt", "a..b"))
        assertEquals(listOf("ok.md", "a..b"), archived)
        assertEquals(listOf(workspaceEntryZipName("w1", "odd\\name.txt")), skipped)
    }
}
