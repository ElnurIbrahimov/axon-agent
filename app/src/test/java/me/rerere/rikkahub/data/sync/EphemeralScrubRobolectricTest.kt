package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Incognito conversations must not ride into a backup. The scrub that removes them sat in the
 * corruption-handler block of requery's openDatabase, so it never ran on a healthy snapshot and
 * had never executed at all. It now runs; this executes it against the app's full schema (every
 * scrub target must exist) and checks what it removes and keeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EphemeralScrubRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(id: String, ephemeral: Boolean, chatId: Long) {
        db.conversationDao().insert(
            ConversationEntity(
                id = id, assistantId = "a1", title = id, nodes = "[]", createAt = 1, updateAt = 1,
                chatSuggestions = "[]", isPinned = false, isEphemeral = ephemeral,
            ),
        )
        db.messageNodeDao().insertAll(
            listOf(MessageNodeEntity(id = "node-$id", conversationId = id, nodeIndex = 0, messages = "[]", selectIndex = 0)),
        )
        db.roomTaskDao().upsert(
            RoomTaskEntity(id = "task-$id", conversationId = id, title = "t", status = "open", createdAtMs = 1, updatedAtMs = 1),
        )
        db.telegramChatDao().upsert(TelegramChatEntity(chatId = chatId, conversationId = id, createdAtMs = 1, lastMessageAtMs = 1))
        val sql = db.openHelper.writableDatabase
        sql.execSQL(
            "INSERT INTO favorites (id, type, ref_key, ref_json, snapshot_json, created_at, updated_at) " +
                "VALUES ('fav-$id', 'node', 'node:$id:node-$id', '{}', '{}', 1, 1)",
        )
        sql.execSQL(
            "INSERT INTO conversation_compaction (conversation_id, summary, source_end_node_id, summary_model_id, " +
                "is_auto, source_token_estimate, created_at) VALUES ('$id', 'summary of $id', 'node-$id', 'm', 0, 1, 1)",
        )
    }

    private fun count(table: String, where: String): Long =
        db.openHelper.readableDatabase.query("SELECT count(*) FROM $table WHERE $where").use { it.moveToFirst(); it.getLong(0) }

    @Test
    fun `the scrub removes incognito conversations and keeps the rest`() = runBlocking {
        seed("secret", ephemeral = true, chatId = 1)
        seed("kept", ephemeral = false, chatId = 2)

        DatabaseBackup.scrubEphemeral(db.openHelper.writableDatabase)

        assertNull(db.conversationDao().getConversationById("secret"))
        assertEquals(emptyList<MessageNodeEntity>(), db.messageNodeDao().getNodesOfConversations(listOf("secret")))
        assertEquals(emptyList<RoomTaskEntity>(), db.roomTaskDao().boardOnce("secret"))
        assertNull(db.telegramChatDao().getByConversationId("secret"))
        // A starred message and the compaction summary carry the chat's text too.
        assertEquals(0L, count("favorites", "ref_key LIKE 'node:secret:%'"))
        assertEquals(0L, count("conversation_compaction", "conversation_id = 'secret'"))
        assertEquals(1L, count("favorites", "ref_key LIKE 'node:kept:%'"))
        assertEquals(1L, count("conversation_compaction", "conversation_id = 'kept'"))

        assertNotNull(db.conversationDao().getConversationById("kept"))
        assertEquals(1, db.messageNodeDao().getNodesOfConversations(listOf("kept")).size)
        assertEquals(1, db.roomTaskDao().boardOnce("kept").size)
        assertNotNull(db.telegramChatDao().getByConversationId("kept"))
    }
}
