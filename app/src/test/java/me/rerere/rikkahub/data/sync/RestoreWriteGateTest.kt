package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Between "restore staged" and the restart that installs it, anything written to the database
 * was silently thrown away with the file the restore set aside. From the publish on, the database
 * now takes no writes (they wait), and the app restarts by itself; the safety copy before it is
 * taken with writes still open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RestoreWriteGateTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: AppDatabase
    private val pool = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        context.deleteDatabase(NAME)
        live = Room.databaseBuilder(context, AppDatabase::class.java, NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        live.openHelper.writableDatabase
    }

    @After
    fun tearDown() {
        pool.shutdownNow()
        live.close()
        context.deleteDatabase(NAME)
    }

    @Test
    fun `a closed gate holds every write and lets reads through, an opened one lets the write land`() {
        val gate = DatabaseWriteGate(
            begin = { live.openHelper.writableDatabase.beginTransaction() },
            end = { live.openHelper.writableDatabase.endTransaction() },
        )
        gate.close()
        assertTrue(gate.isClosed)
        val write = pool.submit {
            live.openHelper.writableDatabase.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) VALUES ('telegram-turn', 't', '[]', 1, 1)",
            )
        }
        assertThrows("the write waits while the gate is closed", TimeoutException::class.java) { write.get(500, TimeUnit.MILLISECONDS) }
        assertEquals("reads go on", 0L, count())

        gate.open()

        write.get(10, TimeUnit.SECONDS)
        assertFalse(gate.isClosed)
        assertEquals(1L, count())
    }

    @Test
    fun `the safety copy is taken with writes open, the gate closes for the publish and stays closed`() = runBlocking {
        val gate = RecordingGate()
        val steps = mutableListOf<String>()

        publishBehindWriteGate(gate, keepCopy = { steps += "copy (gate ${gate.state})"; null }, allowWithoutSafetyCopy = false) {
            steps += "publish (gate ${gate.state})"
        }

        // A copy with files takes minutes: writes held that long would be lost at the restart.
        assertEquals(listOf("copy (gate open)", "publish (gate closed)"), steps)
        assertEquals("closed until the restart", "closed", gate.state)
    }

    @Test
    fun `no safety copy and no confirm publishes nothing and opens the gate again`() = runBlocking {
        val gate = RecordingGate()
        var published = false

        val stopped = runCatching {
            publishBehindWriteGate(gate, keepCopy = { "No space left on device" }, allowWithoutSafetyCopy = false) { published = true }
        }.exceptionOrNull()

        assertTrue(stopped is NoSafetyCopyException)
        assertFalse(published)
        assertEquals("open", gate.state)
    }

    @Test
    fun `a confirmed restore without a copy publishes and keeps the gate closed`() = runBlocking {
        val gate = RecordingGate()
        var published = false

        publishBehindWriteGate(gate, keepCopy = { "No space left on device" }, allowWithoutSafetyCopy = true) { published = true }

        assertTrue(published)
        assertEquals("closed", gate.state)
    }

    @Test
    fun `a publish that fails opens the gate again`() = runBlocking {
        val gate = RecordingGate()

        val failure = runCatching {
            publishBehindWriteGate(gate, keepCopy = { null }, allowWithoutSafetyCopy = false) { throw IOException("rename failed") }
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("open", gate.state)
    }

    private fun count(): Long =
        live.openHelper.readableDatabase.query("SELECT count(*) FROM ConversationEntity").use { it.moveToFirst(); it.getLong(0) }

    private class RecordingGate : WriteGate {
        var state = "open"

        override fun close() {
            state = "closed"
        }

        override fun open() {
            state = "open"
        }
    }

    private companion object {
        const val NAME = "write-gate"
    }
}
