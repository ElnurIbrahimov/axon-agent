package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.ImportedDatabaseReconciler
import me.rerere.rikkahub.data.db.MANUAL_MIGRATIONS
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.repository.ChatBinStore
import me.rerere.rikkahub.data.repository.purgeConversationLinks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The v66 data survives a backup and its restore: a "Recently deleted" chat's side rows ride the
 * archive and still come back with the chat, and a chat waiting on him is still found waiting.
 * The archive copy goes through the same steps a restore takes (snapshot, reconcile, Room open).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BinnedChatBackupRoundTripTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var live: AppDatabase

    @Before
    fun setUp() {
        context.deleteDatabase(SNAPSHOT)
        context.getDatabasePath(SNAPSHOT).parentFile!!.mkdirs()
        live = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        live.close()
        context.deleteDatabase(SNAPSHOT)
    }

    @Test
    fun `a binned chat's side rows and a waiting chat survive backup and restore`() = runBlocking {
        live.conversationDao().insert(chat(BINNED))
        live.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = "b0", conversationId = BINNED, nodeIndex = 0, messages = QUESTION, selectIndex = 0)))
        live.artifactDao().upsert(
            ArtifactEntity(
                id = "artifact-1", title = "Budget sheet", kind = "html", content = "<table></table>", contentHash = "h1",
                source = "chat", conversationId = BINNED, chainKey = "Budget sheet", createdAt = 1_000, updatedAt = 2_000,
            ),
        )
        live.telegramChatDao().upsert(TelegramChatEntity(chatId = 42L, conversationId = BINNED, createdAtMs = 1_000, lastMessageAtMs = 2_000))
        live.withTransaction {
            ChatBinStore(live).keep(
                ChatBinEntity(
                    conversationId = BINNED, assistantId = ASSISTANT, assistantName = "Aura", title = "Trip to Baku", messageCount = 1,
                    conversationJson = "{}", fileUrls = "[]", deletedAt = 1_000, reason = ChatBinReason.DELETED.wire,
                ),
            )
            live.conversationDao().delete(chat(BINNED))
            purgeConversationLinks(live, BINNED, keepRoomBoard = true)
        }
        live.conversationDao().insert(chat(WAITING))
        live.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = "w0", conversationId = WAITING, nodeIndex = 0, messages = PENDING_CALL, selectIndex = 0)))

        val file = context.getDatabasePath(SNAPSHOT)
        DatabaseBackup.createSnapshot(live.openHelper.writableDatabase, file)
        ImportedDatabaseReconciler.reconcileDatabaseFile(file)
        val restored = Room.databaseBuilder(context, AppDatabase::class.java, SNAPSHOT)
            .addMigrations(*MANUAL_MIGRATIONS.toTypedArray())
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(listOf(WAITING), restored.messageNodeDao().conversationIdsWithPendingTool())
            assertEquals(2, restored.chatBinDao().links(BINNED).size)

            assertEquals(BINNED, ChatBinStore(restored).putBack(BINNED) { id -> chat(id) })

            assertEquals("Budget sheet", value(restored, "SELECT title FROM artifacts WHERE conversation_id = '$BINNED'"))
            assertEquals(BINNED, value(restored, "SELECT conversationId FROM telegram_chats WHERE chatId = 42"))
        } finally {
            restored.close()
        }
    }

    private fun value(db: AppDatabase, sql: String): String? =
        db.openHelper.readableDatabase.query(sql).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun chat(id: String) = ConversationEntity(
        id = id, assistantId = ASSISTANT, title = "Trip to Baku", nodes = "[]", createAt = 1_000L, updateAt = 2_000L,
        chatSuggestions = "[]", isPinned = false,
    )

    private companion object {
        const val SNAPSHOT = "binned-roundtrip"
        const val ASSISTANT = "b6f1c0de-5a0c-4d6e-9a43-2f7d1c9e8a01"
        const val BINNED = "7d3c6a52-0c1e-4f53-9d55-3f0e8b1d2a10"
        const val WAITING = "4b1e9f20-6a3d-4c8e-8f21-9d0c7b5e3a44"
        const val QUESTION = """[{"id":"u1","role":"user","parts":[{"type":"text","text":"Where should I stay?"}]}]"""
        const val PENDING_CALL = """[{"id":"r1","role":"assistant","parts":[{"type":"tool","toolCallId":"c","toolName":"t",""" +
            """"input":"{}","output":[],"approvalState":{"type":"pending"}}]}]"""
    }
}
