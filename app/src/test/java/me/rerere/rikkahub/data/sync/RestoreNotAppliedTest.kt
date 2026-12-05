package me.rerere.rikkahub.data.sync

import android.app.Application
import java.io.File
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A restore whose pin wipe marker can't be written is refused before anything is installed,
 * and it says so truthfully: not applied, still staged, try again (not "re-import": a re-import
 * meets the staged one and is refused).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreNotAppliedTest {

    private val dir get() = RuntimeEnvironment.getApplication().noBackupFilesDir

    @After
    fun tearDown() {
        File(dir, "backup-restore").deleteRecursively()
        File(dir, me.rerere.rikkahub.data.pins.PINS_WIPE_MARKER).deleteRecursively()
    }

    @Test
    fun markerFailureLeavesTheRestoreStagedAndSaysSo() = runBlocking {
        val pending = File(dir, "backup-restore/pending").apply { mkdirs() }
        File(pending, "payload").mkdirs()
        // Something the marker can't replace stands where it goes.
        File(dir, me.rerere.rikkahub.data.pins.PINS_WIPE_MARKER).apply { mkdirs() }.resolve("x").writeText("1")

        try {
            BackupManager.applyPendingRestore(RuntimeEnvironment.getApplication(), JsonInstant)
            fail("a restore without its pin wipe marker must be refused")
        } catch (e: RestoreNotAppliedException) {
            assertTrue("nothing was installed: it is still staged", pending.isDirectory)
        }
        assertEquals(
            "The restore was not applied; it is still staged. Restart the app to try again.",
            RuntimeEnvironment.getApplication().getString(me.rerere.rikkahub.R.string.backup_restore_not_applied),
        )
    }

    /**
     * Wave 2 (Z1-C m10): a restore that stays staged (its marker can never be written) used to be
     * tried at every launch with no end. Staged more than a day ago and never begun, it is dropped
     * into failed-* with a notice; one that began installing (a journal) is never dropped.
     */
    @Test
    fun aRestoreStagedOverADayAgoIsDroppedWithANotice() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val pending = File(dir, "backup-restore/pending").apply { mkdirs() }
        File(pending, "payload").mkdirs()
        File(pending, "staged_at").writeText((System.currentTimeMillis() - 25L * 60 * 60 * 1000).toString())

        try {
            BackupManager.applyPendingRestore(app, JsonInstant)
            fail("a stale staged restore is dropped, not tried again")
        } catch (e: RestoreDroppedException) {
            assertFalse("no longer staged", pending.exists())
            assertTrue(File(dir, "backup-restore").listFiles().orEmpty().any { it.name.startsWith("failed-") })
        }
        assertTrue(app.getString(me.rerere.rikkahub.R.string.backup_restore_dropped_stale).contains("dropped"))
    }

    @Test
    fun aRestoreThatBeganInstallingIsNeverDropped() {
        val root = File(dir, "backup-restore")
        val pending = File(root, "pending").apply { mkdirs() }
        File(pending, "journal.json").writeText("[]")
        File(pending, "staged_at").writeText("0")
        val restore = PendingRestore(root, File(dir, "db"), File(dir, "files"))
        assertFalse(restore.dropIfStale(nowMs = System.currentTimeMillis()))
        assertTrue(pending.isDirectory)
        // Fresh and never begun: kept for the next launch too.
        File(pending, "journal.json").delete()
        File(pending, "staged_at").writeText(System.currentTimeMillis().toString())
        assertFalse(restore.dropIfStale(nowMs = System.currentTimeMillis()))
    }
}
