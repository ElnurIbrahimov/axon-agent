package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scenario S1 (R1.2): editing or deleting a message while a reply streams. The stream used to
 * write its chunks back by POSITION into a tree the edit had just changed, so the reply landed
 * on the wrong message or duplicated. Now the reply is stopped first, then the change applies.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatEditDuringReplyScenarioTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    private val u1 = UIMessage.user("first question")
    private val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("first answer")))

    /** Every message in the tree, the later messages each version keeps aside included. */
    private fun Conversation.allMessages(): List<UIMessage> {
        fun walk(nodes: List<me.rerere.rikkahub.data.model.MessageNode>): List<UIMessage> =
            nodes.flatMap { node -> node.messages + node.branches.values.flatMap { walk(it) } }
        return walk(messageNodes)
    }

    /** A chat [u1, a1] whose answer to "second question" is paused after "Hello". */
    private fun chatWithPausedReply(): kotlin.uuid.Uuid {
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(u1, a1))
        rig.send(id, "second question")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }
        return id
    }

    private fun assertSoundTree(conversation: Conversation) {
        val ids = conversation.allMessages().map { it.id }
        assertEquals("no message is in the tree twice", ids.size, ids.toSet().size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `editing an earlier message stops the reply, then edits only that message`() {
        val id = chatWithPausedReply()

        rig.drive { rig.service.editMessage(id, u1.id, listOf(UIMessagePart.Text("first question, reworded"))) }
        val live = rig.awaitIdle(id)

        assertFalse(id in rig.service.generatingConversationIds())
        assertEquals("first question, reworded", live.currentMessages.first().toText())
        val saved = rig.persisted(id)!!
        assertEquals("first question, reworded", saved.currentMessages.first().toText())
        // The partial reply was stopped where it stood and kept, marked as stopped.
        val partial = saved.allMessages().single { it.role == MessageRole.ASSISTANT && it.toText() == "Hello" }
        assertEquals("cancelled", partial.stopReason)
        // The old wording is still a version of the first message.
        assertTrue(saved.allMessages().any { it.id == u1.id && it.toText() == "first question" })
        assertSoundTree(saved)
    }

    @Test
    fun `deleting an earlier answer stops the reply, then deletes only that answer`() {
        val id = chatWithPausedReply()

        rig.drive { rig.service.deleteMessage(id, a1.id) }
        rig.awaitIdle(id)

        val saved = rig.persisted(id)!!
        assertFalse(saved.allMessages().any { it.id == a1.id })
        assertEquals(
            listOf("first question", "second question", "Hello"),
            saved.currentMessages.map { it.toText() },
        )
        assertEquals("cancelled", saved.currentMessages.last().stopReason)
        assertSoundTree(saved)
    }
}
