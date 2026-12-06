package me.rerere.rikkahub.data.repository

import android.app.Application
import android.database.SQLException
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A chat save whose write fails (storage full, a write error at commit) rolls back. The repository
 * must not remember that save's rows as written: if it did, the next save of the same chat skipped
 * them and a finished reply stayed half-saved for good. A save that did commit is still remembered,
 * so streaming saves keep skipping the rows that did not change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FailedSaveRetryTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    private val question = UIMessage.user("Sam asks Dana how long the bread should rest")
    private val halfReply = UIMessage.assistant("Let it rest for")
    private val fullText = "Let it rest for forty minutes, then Leonie shapes the loaves."

    /** A stored chat with a question and a reply cut off half way. */
    private fun storedChat(): Conversation {
        val chat = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(question), MessageNode.of(halfReply)),
        )
        rig.drive { rig.repo.insertConversation(chat, updateSearchIndex = false) }
        return chat
    }

    /** The same chat with the reply finished: only the reply node gets a new message list. */
    private fun finished(chat: Conversation): Conversation {
        val reply = chat.messageNodes[1]
        val done = reply.copy(messages = listOf(halfReply.copy(parts = listOf(UIMessagePart.Text(fullText)))))
        return chat.copy(messageNodes = listOf(chat.messageNodes[0], done))
    }

    private fun storedTexts(id: Uuid): List<String> = rig.persisted(id)!!.currentMessages.map { it.toText() }

    private fun storedRow(nodeId: Uuid): String =
        rig.db.openHelper.readableDatabase.query("SELECT messages FROM message_node WHERE id = ?", arrayOf(nodeId.toString())).use {
            it.moveToFirst()
            it.getString(0)
        }

    @Test
    fun `a save that failed is written in full by the next save of the same chat`() {
        val chat = storedChat()
        val done = finished(chat)
        val db = rig.db.openHelper.writableDatabase
        db.execSQL(
            "CREATE TRIGGER fail_node_write BEFORE UPDATE ON message_node " +
                "BEGIN SELECT RAISE(ABORT, 'no space left'); END",
        )

        assertThrows(SQLException::class.java) {
            rig.drive { rig.repo.updateConversation(done, updateSearchIndex = false) }
        }
        assertEquals(
            "the failed save rolled back",
            listOf(question.toText(), halfReply.toText()),
            storedTexts(chat.id),
        )

        db.execSQL("DROP TRIGGER fail_node_write")
        // The very same object, as the chat screen would save it again.
        rig.drive { rig.repo.updateConversation(done, updateSearchIndex = false) }

        assertEquals(listOf(question.toText(), fullText), storedTexts(chat.id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a save that committed is remembered, so the same chat saved again is not read back`() {
        val chat = storedChat()
        val replyNode = chat.messageNodes[1].id
        val halfRow = storedRow(replyNode)
        val done = finished(chat)
        rig.drive { rig.repo.updateConversation(done, updateSearchIndex = false) }
        assertEquals(listOf(question.toText(), fullText), storedTexts(chat.id))

        // Put the old text back behind the repository's back. A save that remembered its rows
        // trusts them and leaves this row alone; one that forgot them would read the row,
        // see the difference and write the finished reply again.
        rig.db.openHelper.writableDatabase.execSQL(
            "UPDATE message_node SET messages = ? WHERE id = ?",
            arrayOf<Any>(halfRow, replyNode.toString()),
        )
        rig.drive { rig.repo.updateConversation(done, updateSearchIndex = false) }

        assertEquals(listOf(question.toText(), halfReply.toText()), storedTexts(chat.id))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
