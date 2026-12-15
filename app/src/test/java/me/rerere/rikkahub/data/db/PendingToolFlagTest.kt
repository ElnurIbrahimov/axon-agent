package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.repository.ChatBinStore
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Waiting on you" asks which chats' newest shown message holds a tool call waiting on him. It
 * used to read every row of message_node (and search each one's text) on every chat start, stop
 * and open; a flag kept on save, with an index, now answers it from the flagged rows alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PendingToolFlagTest {

    private lateinit var db: AppDatabase
    private val statements = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> statements += sql }, { it.run() })
            .build()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `a row is flagged from its messages whenever it is built`() {
        assertTrue(node("n1", CHAT_A, 0, PENDING).hasPendingTool)
        assertFalse(node("n2", CHAT_A, 0, ANSWERED).hasPendingTool)
        assertFalse(node("n3", CHAT_A, 0, QUESTION).hasPendingTool)
    }

    @Test
    fun `only chats whose newest shown message waits on him are listed`() = runBlocking {
        chats(CHAT_A, CHAT_B, CHAT_C, CHAT_D)
        db.messageNodeDao().insertAll(
            listOf(
                // Waiting: the newest shown node holds the pending call.
                node("a0", CHAT_A, 0, QUESTION), node("a1", CHAT_A, 1, PENDING),
                // An old pending call, answered since by a newer node: not waiting.
                node("b0", CHAT_B, 0, PENDING), node("b1", CHAT_B, 1, ANSWERED),
                // A pending call in a stashed version only: not waiting.
                node("c0", CHAT_C, 0, QUESTION), node("c1", CHAT_C, 1, ANSWERED), node("c2", CHAT_C, 2, PENDING, branchOwner = "a1"),
                // Nothing pending at all.
                node("d0", CHAT_D, 0, QUESTION),
            ),
        )

        assertEquals(listOf(CHAT_A), db.messageNodeDao().conversationIdsWithPendingTool())

        // He answers it: the save rewrites the row and the flag goes with the pending state.
        db.messageNodeDao().update(node("a1", CHAT_A, 1, ANSWERED))
        assertEquals(emptyList<String>(), db.messageNodeDao().conversationIdsWithPendingTool())
    }

    @Test
    fun `the lookup reads the flagged rows through the index, not the whole table`() = runBlocking {
        chats(CHAT_A)
        db.messageNodeDao().insertAll(listOf(node("a0", CHAT_A, 0, QUESTION), node("a1", CHAT_A, 1, PENDING)))
        statements.clear()
        db.messageNodeDao().conversationIdsWithPendingTool()
        val sql = statements.last { it.trimStart().startsWith("SELECT DISTINCT mn.conversation_id") }

        val plan = db.query(SimpleSQLiteQuery("EXPLAIN QUERY PLAN $sql")).use { c ->
            val detail = c.getColumnIndexOrThrow("detail")
            buildList { while (c.moveToNext()) add(c.getString(detail)) }
        }

        assertTrue(plan.toString(), plan.any { it.startsWith("SEARCH") && "index_message_node_has_pending_tool" in it })
        assertTrue("no full read of message_node: $plan", plan.none { it.startsWith("SCAN") })
    }

    @Test
    fun `a chat back from the bin is flagged again from its messages`() = runBlocking {
        chats(CHAT_A)
        db.messageNodeDao().insertAll(listOf(node("a0", CHAT_A, 0, QUESTION), node("a1", CHAT_A, 1, PENDING)))
        val store = ChatBinStore(db)
        db.withTransaction {
            store.keep(
                ChatBinEntity(
                    conversationId = CHAT_A, assistantId = ASSISTANT, assistantName = "Aura", title = "t", messageCount = 2,
                    conversationJson = "{}", fileUrls = "[]", deletedAt = 1_000, reason = ChatBinReason.DELETED.wire,
                ),
            )
            db.conversationDao().delete(chat(CHAT_A))
        }

        store.putBack(CHAT_A) { id -> chat(id) }

        assertEquals(listOf(CHAT_A), db.messageNodeDao().conversationIdsWithPendingTool())
    }

    private suspend fun chats(vararg ids: String) = ids.forEach { db.conversationDao().insert(chat(it)) }

    private fun chat(id: String) = ConversationEntity(
        id = id, assistantId = ASSISTANT, title = "t", nodes = "[]", createAt = 1_000L, updateAt = 2_000L,
        chatSuggestions = "[]", isPinned = false,
    )

    private fun node(id: String, chat: String, index: Int, messages: String, branchOwner: String? = null) =
        MessageNodeEntity(id = id, conversationId = chat, nodeIndex = index, messages = messages, selectIndex = 0, branchOwner = branchOwner)

    private companion object {
        const val ASSISTANT = "b6f1c0de-5a0c-4d6e-9a43-2f7d1c9e8a01"
        const val CHAT_A = "7d3c6a52-0c1e-4f53-9d55-3f0e8b1d2a10"
        const val CHAT_B = "4b1e9f20-6a3d-4c8e-8f21-9d0c7b5e3a44"
        const val CHAT_C = "0c9e8d7f-1a2b-4c3d-8e9f-0a1b2c3d4e5f"
        const val CHAT_D = "9f8e7d6c-5b4a-4321-8fed-cba987654321"
        const val QUESTION = """[{"id":"u1","role":"user","parts":[{"type":"text","text":"Book the hotel?"}]}]"""

        /** One assistant message holding a call in [state], encoded the way the app stores it. */
        fun toolMessage(state: ToolApprovalState): String {
            val tool = UIMessagePart.Tool(toolCallId = "call-1", toolName = "book_hotel", input = "{}", approvalState = state)
            return JsonInstant.encodeToString(ListSerializer(UIMessage.serializer()), listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool))))
        }

        val PENDING = toolMessage(ToolApprovalState.Pending)
        val ANSWERED = toolMessage(ToolApprovalState.Approved)
    }
}
