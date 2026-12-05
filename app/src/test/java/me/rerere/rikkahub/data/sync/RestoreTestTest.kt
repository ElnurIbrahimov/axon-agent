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

    @Test
    fun `the result is kept and the next test is due a week later`() {
        RestoreTest.save(context, RestoreTest.Outcome(atMs = 10_000L, ok = true, chats = 5, snapshot = "auto_x.zip"))
        assertEquals(5, RestoreTest.last(context)!!.chats)
        assertFalse(RestoreTest.isDue(context, nowMs = 10_000L + 60_000L))
        assertTrue(RestoreTest.isDue(context, nowMs = 10_000L + RestoreTest.INTERVAL_MS))
    }
}
