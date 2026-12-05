package me.rerere.rikkahub.data.sync

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Security round pins: auto snapshots live under noBackupFilesDir (the `no_backup` segment
 * is denied by the file tools, the egress tools and the web file server), and legacy
 * archives from the old files/backups/auto location are migrated best-effort.
 */
class AutoSnapshotRunnerDirTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `snapshot directory is backups auto under the given base`() {
        val dir = AutoSnapshotRunner.snapshotDirectory(tmp.root)
        assertEquals(File(tmp.root, "backups/auto").path, dir.path)
    }

    @Test
    fun `legacy snapshots move into the new directory`() {
        val legacy = File(tmp.root, "files/backups/auto").apply { mkdirs() }
        val target = File(tmp.root, "no_backup/backups/auto").apply { mkdirs() }
        File(legacy, "auto_1.zip").writeBytes(byteArrayOf(1, 2, 3))
        File(legacy, "auto_2.zip").writeBytes(byteArrayOf(4, 5))

        AutoSnapshotRunner.migrateLegacySnapshots(legacy = legacy, target = target)

        assertFalse(File(legacy, "auto_1.zip").exists())
        assertFalse(File(legacy, "auto_2.zip").exists())
        assertTrue(File(target, "auto_1.zip").exists())
        assertTrue(File(target, "auto_2.zip").exists())
        assertFalse("an emptied legacy dir is removed", legacy.exists())
    }

    @Test
    fun `an existing target file wins over the legacy copy`() {
        val legacy = File(tmp.root, "files/backups/auto").apply { mkdirs() }
        val target = File(tmp.root, "no_backup/backups/auto").apply { mkdirs() }
        File(legacy, "auto_1.zip").writeBytes(byteArrayOf(9))
        File(target, "auto_1.zip").writeBytes(byteArrayOf(7))

        AutoSnapshotRunner.migrateLegacySnapshots(legacy = legacy, target = target)

        assertEquals(7, File(target, "auto_1.zip").readBytes().first().toInt())
        // the legacy copy stays behind - never deleted data; the path guards refuse it
        assertTrue(File(legacy, "auto_1.zip").exists())
    }

    @Test
    fun `a missing legacy directory is a no-op`() {
        val target = File(tmp.root, "no_backup/backups/auto").apply { mkdirs() }
        AutoSnapshotRunner.migrateLegacySnapshots(legacy = File(tmp.root, "nope"), target = target)
        assertTrue(target.exists())
    }
}
