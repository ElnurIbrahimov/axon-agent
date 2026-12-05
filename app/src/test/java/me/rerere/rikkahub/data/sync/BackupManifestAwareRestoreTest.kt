package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 07-P2 - a restore may not silently skip the database just because the
 * upload/sync checklist excluded it: the archive's own manifest decides for the DB, and
 * the staged result reports what was actually restored.
 */
class BackupManifestAwareRestoreTest {

    @Test
    fun `manifest database wins over an unchecked selection`() {
        assertTrue(effectiveIncludeDatabase(manifestHasDatabase = true, selected = false))
        assertTrue(effectiveIncludeDatabase(manifestHasDatabase = true, selected = true))
        assertTrue(effectiveIncludeDatabase(manifestHasDatabase = false, selected = true))
        // No manifest (older archives) or a DB-less archive: selection behavior unchanged.
        assertFalse(effectiveIncludeDatabase(manifestHasDatabase = false, selected = false))
        assertFalse(effectiveIncludeDatabase(manifestHasDatabase = null, selected = false))
    }

    @Test
    fun `restore contents summarise what was actually staged`() {
        val contents = RestoreContents(database = true, settings = true, files = 3, workspace = 1)
        assertEquals("database, files (3), workspace (1), settings", contents.summary())
        assertEquals("no data", RestoreContents().summary())
        assertFalse(RestoreContents(credentials = true).summary().contains("database"))
    }

    @Test
    fun `manifest decodes and garbage falls back to null`() {
        val json = Json { ignoreUnknownKeys = true }
        val bytes = json
            .encodeToString(BackupManifest.serializer(), BackupManifest(includesDatabase = true))
            .encodeToByteArray()
        assertEquals(true, decodeBackupManifest(json, bytes)?.includesDatabase)
        assertNull(decodeBackupManifest(json, "not json".encodeToByteArray()))
    }

    @Test
    fun `stageRestore consults the manifest before iterating entries`() {
        val src = File("src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "stageRestore must derive the database flag from the manifest",
            src.contains("effectiveIncludeDatabase(manifest?.includesDatabase, includeDatabase)"),
        )
        assertTrue(src.contains("BACKUP_MANIFEST_ENTRY"))
        // Ten-lens 2026-10-11 F5 - FILES/WORKSPACE mirror the same manifest authority.
        assertTrue(src.contains("effectiveIncludeDatabase(manifest?.includesFiles, includeFiles)"))
        assertTrue(src.contains("effectiveIncludeDatabase(manifest?.includesWorkspace, includeWorkspace)"))
        assertTrue(src.contains("extractFiles && isAttachment(entry.name)"))
        assertTrue(src.contains("extractWorkspace && isWorkspaceEntry(entry.name)"))
    }
}
