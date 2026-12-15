package me.rerere.rikkahub.data.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The weekly restore test unpacks the newest snapshot into a scratch copy and checks it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreTestTest {

    private val context: Application = ApplicationProvider.getApplicationContext()

    private fun snapshot(withDatabase: Boolean, chats: Int = 3): File {
        val db = File(context.cacheDir, "source-${System.nanoTime()}.db")
        SQLiteDatabase.openOrCreateDatabase(db, null).use { database ->
            database.execSQL("CREATE TABLE conversationentity (id TEXT PRIMARY KEY, title TEXT)")
            repeat(chats) { database.execSQL("INSERT INTO conversationentity VALUES ('c$it', 'chat $it')") }
        }
        val zip = File(context.cacheDir, "auto_test-${System.nanoTime()}.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry("manifest.json"))
            out.write("{}".toByteArray())
            out.closeEntry()
            if (withDatabase) {
                out.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
                db.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }

    @Test
    fun `a good snapshot passes and counts its chats`() = runBlocking {
        val outcome = RestoreTest.run(context, snapshot(withDatabase = true, chats = 3), nowMs = 1_000L)
        assertTrue(outcome.detail, outcome.ok)
        assertEquals(3, outcome.chats)
        assertFalse("scratch copy removed", File(context.cacheDir, "restore-test").exists())
    }

    @Test
    fun `a snapshot without its database fails`() = runBlocking {
        val outcome = RestoreTest.run(context, snapshot(withDatabase = false), nowMs = 1_000L)
        assertFalse(outcome.ok)
    }

    private val passphrase = "correct horse battery"
    private val safeName = "axon_safe_20261212_030000.zip"

    /** A nightly safe backup as it sits in his folder: the archive, encrypted. */
    private fun safeBackup(withDatabase: Boolean = true, chats: Int = 3): File =
        snapshot(withDatabase, chats).also { BackupCipher.encrypt(it, passphrase.toCharArray()) }

    @Test
    fun `a good safe backup opens like a restore would, on a scratch copy, and counts its chats`() = runBlocking {
        var openedAt: File? = null
        val outcome = RestoreTest.runSafeBackup(
            context, safeBackup(chats = 4), safeName, passphrase.toCharArray(), nowMs = 1_000L,
            openAtCurrentSchema = { openedAt = it },
        )

        assertTrue(outcome.detail, outcome.ok)
        assertEquals(4, outcome.chats)
        assertEquals(safeName, outcome.snapshot)
        val scratch = File(context.cacheDir, "restore-test")
        assertEquals("opened on the scratch copy, never the live database", scratch.absolutePath, openedAt!!.parentFile!!.absolutePath)
        assertFalse("scratch copy removed", scratch.exists())
    }

    @Test
    fun `a safe backup whose database does not open at the current schema fails the test`() = runBlocking {
        val outcome = RestoreTest.runSafeBackup(
            context, safeBackup(), safeName, passphrase.toCharArray(), nowMs = 1_000L,
            openAtCurrentSchema = { throw IllegalStateException("no such column: effective_at") },
        )

        assertFalse(outcome.ok)
        assertTrue(outcome.detail, outcome.detail!!.startsWith("the database does not open at the current schema"))
        assertFalse(File(context.cacheDir, "restore-test").exists())
    }

    @Test
    fun `a damaged database in the safe backup fails its integrity check before it is opened`() = runBlocking {
        val zip = File(context.cacheDir, "damaged-${System.nanoTime()}.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            out.putNextEntry(ZipEntry(DatabaseBackup.ARCHIVE_DATABASE))
            out.write(ByteArray(8192) { (it * 31).toByte() })
            out.closeEntry()
        }
        BackupCipher.encrypt(zip, passphrase.toCharArray())
        var opened = false

        val outcome = RestoreTest.runSafeBackup(
            context, zip, safeName, passphrase.toCharArray(), nowMs = 1_000L,
            openAtCurrentSchema = { opened = true },
        )

        assertFalse(outcome.ok)
        assertFalse("never handed to Room", opened)
    }

    @Test
    fun `a safe backup without its database or under another passphrase fails`() = runBlocking {
        val noDatabase = RestoreTest.runSafeBackup(
            context, safeBackup(withDatabase = false), safeName, passphrase.toCharArray(), nowMs = 1_000L,
            openAtCurrentSchema = {},
        )
        val otherPassphrase = RestoreTest.runSafeBackup(
            context, safeBackup(), safeName, "not it".toCharArray(), nowMs = 1_000L,
            openAtCurrentSchema = {},
        )

        assertFalse(noDatabase.ok)
        assertFalse(otherPassphrase.ok)
    }

    @Test
    fun `the week's result is the copy that failed, else the last one tested`() {
        val snapshotOk = RestoreTest.Outcome(1L, true, 3, "auto_x.zip")
        val safeFailed = RestoreTest.Outcome(1L, false, 0, safeName, "the database failed its integrity check")
        val safeOk = RestoreTest.Outcome(1L, true, 3, safeName)

        assertEquals(safeFailed, RestoreTest.verdict(listOf(snapshotOk, safeFailed)))
        assertEquals(safeOk, RestoreTest.verdict(listOf(snapshotOk, safeOk)))
        assertEquals(null, RestoreTest.verdict(emptyList()))
    }

    @Test
    fun `the result is kept and the next test is due a week later`() {
        RestoreTest.save(context, RestoreTest.Outcome(atMs = 10_000L, ok = true, chats = 5, snapshot = "auto_x.zip"))
        assertEquals(5, RestoreTest.last(context)!!.chats)
        assertFalse(RestoreTest.isDue(context, nowMs = 10_000L + 60_000L))
        assertTrue(RestoreTest.isDue(context, nowMs = 10_000L + RestoreTest.INTERVAL_MS))
    }
}
