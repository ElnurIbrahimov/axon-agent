package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.s3.S3Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - workspace user-file backup: zip naming, the restore allowlist (only
 * `workspaces/<root>/files/...` may install; the rootfs and tmp areas never can), and
 * the enum plumbing so remote syncs carry the item when selected.
 */
class WorkspaceBackupTest {

    @Test
    fun `workspace entries round-trip by their zip names`() {
        val name = workspaceEntryZipName("default", "notes/todo.md")
        assertEquals("workspaces/default/files/notes/todo.md", name)
        assertTrue(isWorkspaceEntry(name))
    }

    @Test
    fun `only the user-files area is restorable`() {
        assertTrue(isWorkspaceEntry("workspaces/default/files/a.txt"))
        assertTrue(isWorkspaceEntry("workspaces/w-2/files/deep/nested/x.bin"))
        // Rootfs and temp areas must never restore.
        assertFalse(isWorkspaceEntry("workspaces/default/linux/rootfs/bin/sh"))
        assertFalse(isWorkspaceEntry("workspaces/default/tmp/scratch.bin"))
        // Not a workspace entry at all.
        assertFalse(isWorkspaceEntry("upload/photo.jpg"))
        assertFalse(isWorkspaceEntry("workspaces/default/files"))
    }

    @Test
    fun `traversal and malformed names are refused`() {
        assertFalse(isWorkspaceEntry("workspaces/default/files/../secret"))
        assertFalse(isWorkspaceEntry("workspaces/default/files/a\\\\b"))
        assertFalse(isWorkspaceEntry("workspaces//files/a.txt"))
        assertFalse(isWorkspaceEntry("workspaces/default/files/"))
        assertFalse(isWorkspaceEntry("workspaces/default/files//x"))
    }

    @Test
    fun `workspace item is distinct from attachments`() {
        assertFalse(isAttachment("workspaces/default/files/a.txt"))
        assertTrue(isAttachment("upload/photo.jpg"))
    }

    @Test
    fun `backup items include workspace and defaults stay conservative`() {
        assertTrue(WebDavConfig.BackupItem.WORKSPACE in WebDavConfig.BackupItem.entries)
        assertTrue(S3Config.BackupItem.WORKSPACE in S3Config.BackupItem.entries)
        // Remote sync defaults must not silently start shipping workspace files.
        assertFalse(WebDavConfig.BackupItem.WORKSPACE in WebDavConfig().items)
        assertFalse(S3Config.BackupItem.WORKSPACE in S3Config().items)
    }

    @Test
    fun `manifest carries the workspace flag`() {
        assertFalse(BackupManifest().includesWorkspace)
        assertTrue(BackupManifest(includesWorkspace = true).includesWorkspace)
    }
}
