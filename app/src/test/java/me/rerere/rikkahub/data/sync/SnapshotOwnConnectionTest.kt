package me.rerere.rikkahub.data.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A backup's database copy no longer holds the app's one writer connection. VACUUM INTO ran on
 * Room's connection, so every chat save, Telegram turn and cron run waited for the whole copy (and
 * a restore's write gate, which holds that writer, would have waited forever for its own safety
 * copy). It runs on a read-only connection of its own now, beside a write in progress.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SnapshotOwnConnectionTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: AppDatabase
    private val pool = Executors.newFixedThreadPool(2)

    @Before
    fun setUp() {
        context.deleteDatabase(LIVE)
        context.deleteDatabase(SNAPSHOT)
        live = Room.databaseBuilder(context, AppDatabase::class.java, LIVE)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        pool.shutdownNow()
        live.close()
        context.deleteDatabase(LIVE)
        context.deleteDatabase(SNAPSHOT)
        context.deleteDatabase(DAMAGED)
    }

    @Test
    fun `the copy is taken while a write is open and holds only what was committed`() = runBlocking {
        live.conversationDao().insert(chat("committed"))
        val writing = CountDownLatch(1)
        val finishWrite = CountDownLatch(1)
        val writer = pool.submit {
            val db = live.openHelper.writableDatabase
            db.beginTransaction()
            try {
                db.execSQL(
                    "INSERT INTO ConversationEntity (id, assistant_id, title, nodes, create_at, update_at) " +
                        "VALUES ('uncommitted', 'a', 'Half written', '[]', 1, 1)",
                )
                writing.countDown()
                finishWrite.await(20, TimeUnit.SECONDS)
            } finally {
                db.endTransaction()
            }
        }
        writing.await(10, TimeUnit.SECONDS)
        val destination = context.getDatabasePath(SNAPSHOT)
        try {
            pool.submit {
                DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, destination, this@SnapshotOwnConnectionTest::frameworkReadOnlyVacuum)
            }.get(10, TimeUnit.SECONDS)
        } finally {
            finishWrite.countDown()
            writer.get(10, TimeUnit.SECONDS)
        }

        val ids = SQLiteDatabase.openDatabase(destination.path, null, SQLiteDatabase.OPEN_READONLY).use { copy ->
            copy.rawQuery("SELECT id FROM ConversationEntity ORDER BY id", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
        }
        assertEquals(listOf("committed"), ids)
    }

    @Test
    fun `the shipped copier opens the live file read-only with a handler that keeps it`() {
        var flags = -1
        var handler: io.requery.android.database.DatabaseErrorHandler? = null
        val failure = runCatching {
            DatabaseBackup.vacuumReadOnly("/data/live/rikka_hub", File("copy.db")) { _, f, h ->
                flags = f
                handler = h
                throw OpenedHere()
            }
        }.exceptionOrNull()

        assertTrue(failure is OpenedHere)
        assertEquals(io.requery.android.database.sqlite.SQLiteDatabase.OPEN_READONLY, flags)
        assertSame("never requery's default handler, which deletes a damaged database", DatabaseBackup.KEEP_LIVE_DATABASE, handler)
    }

    @Test
    fun `damage found while copying fails the backup and leaves the live file as it was`() {
        val source = context.getDatabasePath(DAMAGED)
        source.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(source, null).use { db ->
            db.execSQL("CREATE TABLE chats (id INTEGER PRIMARY KEY, body TEXT)")
            db.beginTransaction()
            repeat(2_000) { db.execSQL("INSERT INTO chats (body) VALUES (?)", arrayOf<Any>("message $it ".repeat(20))) }
            db.setTransactionSuccessful()
            db.endTransaction()
        }
        // Scribble over a run of table pages in the middle of the file, as bad flash would.
        java.io.RandomAccessFile(source, "rw").use { file ->
            file.seek(4096L * 6)
            file.write(ByteArray(4096 * 4) { 0x5A })
        }
        val before = source.readBytes()
        val destination = context.getDatabasePath(SNAPSHOT)

        val failure = runCatching {
            DatabaseBackup.vacuumExplainingDamage(destination) { frameworkReadOnlyVacuum(source.path, destination) }
        }.exceptionOrNull()

        assertEquals(DatabaseBackup.DAMAGED_LIVE_DATABASE, failure?.message)
        assertTrue("the live file is still there", source.isFile)
        assertArrayEquals("and unchanged", before, source.readBytes())
        assertFalse("no half-written copy", destination.exists())
    }

    @Test
    fun `the damage handler says so and touches nothing`() {
        val chats = "chats".toByteArray()
        val file = context.getDatabasePath(DAMAGED).apply { parentFile!!.mkdirs(); writeBytes(chats) }
        DatabaseBackup.onLiveDatabaseDamage(file.path)
        DatabaseBackup.KEEP_LIVE_DATABASE.onCorruption(null)
        assertArrayEquals(chats, file.readBytes())
    }

    /**
     * The shipped copier opens the app's bundled requery SQLite, whose native library does not load
     * on the JVM. The platform SQLite stands in here with the same read-only open and the same
     * damage handling (a handler that only reports, never the platform default, which deletes).
     */
    private fun frameworkReadOnlyVacuum(source: String, destination: File) {
        SQLiteDatabase.openDatabase(source, null, SQLiteDatabase.OPEN_READONLY) { db -> DatabaseBackup.onLiveDatabaseDamage(db.path) }.use {
            it.execSQL("VACUUM main INTO ?", arrayOf<Any>(destination.absolutePath))
        }
    }

    private class OpenedHere : RuntimeException()

    private fun chat(id: String) = ConversationEntity(
        id = id, assistantId = "a", title = "Trip to Baku", nodes = "[]", createAt = 1L, updateAt = 1L,
        chatSuggestions = "[]", isPinned = false,
    )

    private companion object {
        const val LIVE = "snapshot-live"
        const val SNAPSHOT = "snapshot-copy"
        const val DAMAGED = "snapshot-damaged"
    }
}
