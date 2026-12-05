package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 07-P3 - file-level pins for the backup cache/temp hygiene batch: the sweep
 * covers every temp-archive prefix, archive copies are capped, remote restores pre-check
 * free space, export reads are bounded, and Cherry re-imports don't stack duplicates.
 */
class BackupHygienePinsTest {

    private fun read(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `every archive drops its pinned approvals and every restore wipes them`() {
        // Same phone, same Keystore key: a pin restored from an archive would still pass its
        // MAC, even one he revoked since. So no archive carries pins, whatever its options.
        val src = read("src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        val snapshot = src.indexOf("DatabaseBackup.createSnapshot(database.openHelper.writableDatabase, snapshot)")
        val strip = src.indexOf("DatabaseBackup.stripPins(context, snapshot)")
        assertTrue("the archive's database copy is stripped of pins", snapshot >= 0 && strip > snapshot)
        assertTrue(
            "unconditionally (the local pre-restore copy too)",
            !src.substring(snapshot, strip).contains("if (") && !src.substring(strip - 40, strip).contains("keepIncognito"),
        )
        assertTrue("a staged restore's database is wiped of pins", src.contains("DatabaseBackup.scrubPins(room.openHelper.writableDatabase)"))
        assertTrue("any applied restore leaves the wipe marker", src.contains("PINS_WIPE_MARKER"))
    }

    @Test
    fun markerWrittenBeforeApply() {
        // A restore that dies midway, or a marker write that fails after it, must not keep pins:
        // the marker is written durably BEFORE anything is installed, and no marker, no restore.
        val src = read("src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        val body = Regex("suspend fun applyPendingRestore\\([\\s\\S]*?\\n        }\\n").find(src)!!.value
        val marker = body.indexOf("PendingRestore.writeDurably(File(context.noBackupFilesDir, me.rerere.rikkahub.data.pins.PINS_WIPE_MARKER)")
        val apply = body.indexOf("restore.apply {")
        assertTrue("the pin wipe marker is written before the restore is applied", marker in 0 until apply)
        assertTrue("a marker that can't be written refuses the restore", body.substring(marker, apply).contains("throw RestoreNotAppliedException("))
        // And the launch says what is true: not applied, still staged (RestoreNotAppliedTest).
        val app = read("src/main/java/me/rerere/rikkahub/AxonApp.kt")
        val notApplied = app.indexOf("catch (e: RestoreNotAppliedException)")
        assertTrue(notApplied >= 0 && app.indexOf("toastOnMain(R.string.backup_restore_not_applied)", notApplied) > notApplied)
    }

    @Test
    fun `stale temp sweep covers the remote-restore and export archives`() {
        val src = read("src/main/java/me/rerere/rikkahub/data/sync/BackupManager.kt")
        assertTrue(src.contains("it.name.startsWith(\"restore-\")"))
        assertTrue(src.contains("it.name.startsWith(\"backup_\")"))
    }

    @Test
    fun `archive copies into the cache are capped`() {
        val src = read("src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt")
        assertTrue(src.contains("MAX_RESTORE_ARCHIVE_BYTES"))
        // The three import branches and the browser all go through the guarded helper.
        assertTrue(
            "guarded copy used at every site",
            src.split("copyArchiveToCache(context, sourceUri, tempFile)").size - 1 >= 4,
        )
    }

    @Test
    fun `remote restores check free space and export reads are bounded`() {
        val webdav = read("src/main/java/me/rerere/rikkahub/data/sync/webdav/WebDavSync.kt")
        val s3 = read("src/main/java/me/rerere/rikkahub/data/sync/S3Sync.kt")
        assertTrue(webdav.contains("free - item.size < 64L * 1024 * 1024"))
        assertTrue(s3.contains("free - item.size < 64L * 1024 * 1024"))
        val export = read("src/main/java/me/rerere/rikkahub/data/export/ExportSerializer.kt")
        assertTrue(export.contains("READ_URI_MAX_CHARS"))
    }

    @Test
    fun `cherry imports skip providers that are already configured`() {
        val src = read("src/main/java/me/rerere/rikkahub/ui/pages/backup/BackupVM.kt")
        assertTrue(src.contains("it::class == candidate::class && it.name == candidate.name"))
    }
}
