package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Ten-lens 07-P2 - the in-app snapshot browser lists the auto snapshots newest-first and
 * ignores foreign files (the directory holds only snapshots today, but the browser must
 * never surface arbitrary names).
 */
class AutoSnapshotListTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun `lists only snapshot files, newest first`() {
        val dir = File(temporary.root, "auto")
        dir.mkdirs()
        File(dir, "auto_20260101_010101.zip").writeText("a")
        File(dir, "auto_20260102_010101.zip").writeText("b")
        File(dir, "auto_20260103_010101.zip").writeText("c")
        File(dir, "notes.txt").writeText("x")
        File(dir, "auto_dir.zip").mkdirs()

        val listed = AutoSnapshotRunner.listSnapshots(dir).map { it.name }
        assertEquals(
            listOf("auto_20260103_010101.zip", "auto_20260102_010101.zip", "auto_20260101_010101.zip"),
            listed,
        )
    }

    @Test
    fun `missing directory lists empty`() {
        assertEquals(emptyList<File>(), AutoSnapshotRunner.listSnapshots(File(temporary.root, "none")))
    }

    @Test
    fun `the tab reaches the snapshots in-app and restores through the staged path`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt").readText().replace("\r\n", "\n")
        assertTrue("snapshots must be listed from the app-private dir", src.contains("AutoSnapshotRunner.listSnapshots("))
        assertTrue(src.contains("AutoSnapshotRunner.snapshotDirectory(context.noBackupFilesDir)"))
        assertTrue("restore goes through the staged path", src.contains("restoreLocal(snapshot, passphrase = null, temporary = false)"))
        assertTrue(src.contains("vm.restoreFromLocalFile(file, passphrase, allowWithoutSafetyCopy)"))
    }
}
