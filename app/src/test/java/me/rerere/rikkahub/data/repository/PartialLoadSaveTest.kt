package me.rerere.rikkahub.data.repository

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R5.2: one stored message that no longer decodes. Opening the chat threw out of the whole load;
 * and a chat loaded without that row deleted it for good on its next save.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PartialLoadSaveTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    private fun rowCount(id: kotlin.uuid.Uuid): Int =
        rig.db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM message_node WHERE conversation_id = ?", arrayOf(id.toString())).use {
            it.moveToFirst()
            it.getInt(0)
        }

    @Test
    fun `an undecodable row neither blocks opening nor gets deleted by the next save`() {
        val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("an answer")))
        val id = rig.newChat(listOf(UIMessage.user("a question"), answer, UIMessage.user("another")))
        assertEquals(3, rowCount(id))
        val brokenNode = rig.persisted(id)!!.messageNodes[1].id
        rig.db.openHelper.writableDatabase.execSQL(
            "UPDATE message_node SET messages = '{not json' WHERE id = ?",
            arrayOf(brokenNode.toString()),
        )

        val loaded = rig.drive { rig.repo.getConversationById(id) }!!
        assertEquals(listOf("a question", "another"), loaded.currentMessages.map { it.toText() })

        rig.drive { rig.repo.updateConversation(loaded.copy(title = "renamed")) }
        assertEquals("the unreadable row is still there", 3, rowCount(id))
    }
}
