package me.rerere.rikkahub.data.sync

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * dig 07 F-03 - the staged-WAL fixture: a database whose committed data lives in its `-wal`
 * sidecar must merge (checkpoint) BEFORE the integrity probe, so the probe judges the bytes
 * the app will open, and the merged copy must still contain the row.
 */
@RunWith(AndroidJUnit4::class)
class StagedWalMergeTest {

    @Test
    fun stagedWalMergesBeforeProbe() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.cacheDir, "staged-wal-merge").apply { mkdirs() }
        val staged = File(dir, "staged.db")
        listOf("", "-wal", "-shm").forEach { File(staged.path + it).delete() }

        // Writer stays open so the -wal sidecar remains on disk with uncheckpointed frames.
        val writer = SQLiteDatabase.openOrCreateDatabase(staged, null)
        writer.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        writer.execSQL("CREATE TABLE t (x INTEGER)")
        writer.beginTransaction()
        writer.execSQL("INSERT INTO t VALUES (1)")
        writer.setTransactionSuccessful()
        writer.endTransaction()
        assertTrue("precondition: WAL holds the committed frame", File(staged.path + "-wal").exists())

        // Copy the trio to the restore-staging shape, then release the writer.
        val copy = File(dir, "staged-copy.db")
        listOf("", "-wal", "-shm").forEach { File(copy.path + it).delete() }
        staged.copyTo(copy, overwrite = true)
        File(staged.path + "-wal").copyTo(File(copy.path + "-wal"), overwrite = true)
        File(staged.path + "-shm").takeIf { it.exists() }?.copyTo(File(copy.path + "-shm"), overwrite = true)
        writer.close()

        // Merge + probe on the copy: checkpoint folds the frames in, integrity passes, the
        // row made it, and TRUNCATE leaves no WAL frames behind.
        assertTrue(mergeStagedWalForProbe(copy))
        assertTrue(backupDatabaseIntegrityOk(copy))
        val wal = File(copy.path + "-wal")
        assertTrue("TRUNCATE checkpoint leaves no WAL frames", !wal.exists() || wal.length() == 0L)
        SQLiteDatabase.openDatabase(copy.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM t", null).use { c ->
                c.moveToFirst()
                assertEquals(1, c.getInt(0))
            }
        }

        listOf("", "-wal", "-shm").forEach { File(copy.path + it).delete() }
        listOf("", "-wal", "-shm").forEach { File(staged.path + it).delete() }
    }
}
