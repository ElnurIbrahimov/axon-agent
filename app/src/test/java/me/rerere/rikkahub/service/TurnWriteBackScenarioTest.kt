package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A reply is written back into the chat by message id, so the chat changing while the reply is
 * written never moves a message into another message's node or makes it a version of it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnWriteBackScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun Conversation.texts() = currentMessages.map { it.toText() }

    private fun Conversation.assertOneVersionEach() {
        assertTrue("one version per node: ${messageNodes.map { it.messages.size }}", messageNodes.all { it.messages.size == 1 })
        val ids = messageNodes.flatMap { node -> node.messages.map { it.id } }
        assertEquals("no message twice", ids.size, ids.toSet().size)
    }

    @Test
    fun `Undo of a deleted message while a reply is written puts it back without moving the reply`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("The ferry leaves at nine", pauseAfterChunk = 1))
        val hello = UIMessage.assistant("Hello Sam")
        val id = rig.newChat(listOf(UIMessage.user("Hi, it's Sam"), hello))
        // He deletes "Hello Sam" (the chat screen keeps the chat as it was for the Undo), then asks.
        val beforeDelete = rig.service.getConversationFlow(id).value
        rig.drive { rig.service.deleteMessage(id, hello) }
        rig.send(id, "When does the ferry leave?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "The ferry le" }

        // The Undo lands while the reply is half written: "Hello Sam" goes back at its place.
        rig.drive { rig.service.restoreConversation(beforeDelete) }
        rig.provider.gate(MODEL_ID, 1).release()
        val done = rig.awaitIdle(id)

        val expected = listOf("Hi, it's Sam", "Hello Sam", "When does the ferry leave?", "The ferry leaves at nine")
        assertEquals(expected, done.texts())
        done.assertOneVersionEach()
        val saved = rig.persisted(id)!!
        assertEquals(expected, saved.texts())
        saved.assertOneVersionEach()
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stream retried after its opening chunk leaves one reply with one version`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(
            MODEL_ID,
            GatedScriptedProvider.Step.Reply(
                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Dana booked the table"))),
                breakFirstRead = java.io.IOException("connection reset"),
            ),
        )
        val id = rig.newChat()

        rig.send(id, "Did Dana book the table?")
        rig.awaitState(id, timeoutMs = 15_000) { it.currentMessages.lastOrNull()?.toText() == "Dana booked the table" }
        val done = rig.awaitIdle(id, timeoutMs = 15_000)

        assertEquals(listOf("Did Dana book the table?", "Dana booked the table"), done.texts())
        done.assertOneVersionEach()
        assertEquals("the retry is the same request read again", 1, rig.provider.requests.size)
        assertEquals(listOf("Did Dana book the table?", "Dana booked the table"), rig.persisted(id)!!.texts())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
