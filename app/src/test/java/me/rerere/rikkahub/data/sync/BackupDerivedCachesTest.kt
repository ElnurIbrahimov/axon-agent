package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The copy that leaves the phone (the smaller Telegram copy) carries no rebuildable search cache:
 * its database copy has the meaning-search vectors and the keyword index emptied, the chats stay,
 * and the live database keeps both caches. A restore rebuilds them on its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupDerivedCachesTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: AppDatabase

    @Before
    fun setUp() {
        context.deleteDatabase(SNAPSHOT)
        context.getDatabasePath(SNAPSHOT).parentFile!!.mkdirs()
        live = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        live.close()
        context.deleteDatabase(SNAPSHOT)
    }

    private fun count(db: AppDatabase, table: String): Long =
        db.openHelper.readableDatabase.query("SELECT count(*) FROM $table").use { it.moveToFirst(); it.getLong(0) }

    @Test
    fun `the copy has no vectors or keyword index, keeps every chat, and the live database keeps both`() = runBlocking {
        live.conversationDao().insert(
            ConversationEntity(
                id = "c1", assistantId = "a1", title = "Trip with Dana", nodes = "[]", createAt = 1, updateAt = 1,
                chatSuggestions = "[]", isPinned = false,
            ),
        )
        val sql = live.openHelper.writableDatabase
        sql.execSQL(
            "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index, branched) " +
                "VALUES ('n1', 'c1', 0, '[]', 0, 0)",
        )
        listOf("m1", "m2").forEach { id ->
            sql.execSQL(
                "INSERT INTO MessageEmbeddingEntity (message_id, conversation_id, model, text_hash, vector, updated_at, effective_at) " +
                    "VALUES ('$id', 'c1', 'embed-small', 'h-$id', X'0000803F0000003F', 1000, 1000)",
            )
        }

        DatabaseBackup.createSnapshot(sql, context.getDatabasePath(SNAPSHOT))
        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            val db = copy.openHelper.writableDatabase
            // The keyword index is an fts5 table the app makes outside Room; a plain table of the
            // same name stands in for it (the host SQLite may not have fts5).
            db.execSQL("CREATE TABLE IF NOT EXISTS message_fts (conversation_id TEXT, content TEXT)")
            db.execSQL("INSERT INTO message_fts (conversation_id, content) VALUES ('c1', 'the trip with Dana')")
            assertEquals("the copy starts with the vectors", 2L, count(copy, "MessageEmbeddingEntity"))

            DatabaseBackup.scrubDerivedCaches(db)

            assertEquals("no vectors in the copy", 0L, count(copy, "MessageEmbeddingEntity"))
            assertEquals("no keyword index in the copy", 0L, count(copy, "message_fts"))
            assertEquals("the chat stays", 1L, count(copy, "conversationentity"))
            assertEquals("its messages stay", 1L, count(copy, "message_node"))
        } finally {
            copy.close()
        }

        assertEquals("the live database keeps its vectors", 2L, count(live, "MessageEmbeddingEntity"))
    }

    @Test
    fun `a copy without a keyword index is scrubbed all the same`() {
        live.openHelper.writableDatabase.execSQL(
            "INSERT INTO MessageEmbeddingEntity (message_id, conversation_id, model, text_hash, vector, updated_at, effective_at) " +
                "VALUES ('m1', 'c9', 'embed-small', 'h1', X'00', 1, 1)",
        )
        DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, context.getDatabasePath(SNAPSHOT))
        val copy = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT).allowMainThreadQueries().build()
        try {
            DatabaseBackup.scrubDerivedCaches(copy.openHelper.writableDatabase)
            assertEquals(0L, count(copy, "MessageEmbeddingEntity"))
        } finally {
            copy.close()
        }
    }

    private companion object {
        const val SNAPSHOT = "derived-caches-snapshot.db"
    }
}
