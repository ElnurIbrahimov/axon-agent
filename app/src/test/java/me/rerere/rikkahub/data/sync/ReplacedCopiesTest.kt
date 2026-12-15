package me.rerere.rikkahub.data.sync

import android.app.Application
import me.rerere.rikkahub.data.db.CorruptDatabaseQuarantine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile

/**
 * The database a completed restore replaced (holding the chats written since that backup) was kept
 * a week under no_backup/backup-restore/replaced-<time>, but nothing listed it: getting a chat back
 * needed adb. The Backup page now lists each one and opens it in the browser to merge chats back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplacedCopiesTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `the replaced databases are listed newest first, folders without one left out`() {
        val root = temp.newFolder("backup-restore")
        replaced(root, 1_000L, withDatabase = true)
        replaced(root, 3_000L, withDatabase = true)
        replaced(root, 2_000L, withDatabase = false)
        File(root, "failed-123").mkdirs()
        File(root, "replaced-not-a-time/originals/database").mkdirs()

        val copies = PendingRestore.replacedCopies(root)

        assertEquals(listOf(3_000L, 1_000L), copies.map { it.replacedAtMs })
        assertEquals(File(root, "replaced-3000/originals/database"), copies.first().databaseFolder)
    }

    @Test
    fun `a listed copy opens as an archive the browser can read`() {
        val root = temp.newFolder("backup-restore")
        replaced(root, 1_000L, withDatabase = true)
        val copy = PendingRestore.replacedCopies(root).single()

        val archive = CorruptDatabaseQuarantine.salvageArchive(copy.databaseFolder, temp.newFolder("cache"))

        assertNotNull(archive)
        val names = ZipFile(archive!!).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }
        assertTrue(names.toString(), DatabaseBackup.ARCHIVE_DATABASE in names && BACKUP_MANIFEST_ENTRY in names)
    }

    private fun replaced(root: File, atMs: Long, withDatabase: Boolean) {
        val database = File(root, "replaced-$atMs/originals/database").apply { mkdirs() }
        File(root, "replaced-$atMs/originals/files").mkdirs()
        if (withDatabase) File(database, "rikka_hub").writeBytes(ByteArray(4096) { 1 })
    }
}
