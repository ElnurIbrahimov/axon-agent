package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** A chat brought back from "Recently deleted" while its Undo still shows cannot be put back twice. */
class ChatDeleteUndoTest {

    @Test
    fun `restoring the chat from Recently deleted ends its Undo`() {
        val deleted = Conversation.ofId(Uuid.random())
        assertNull(undoAfterBinRestore(deleted, restoredId = deleted.id))
    }

    @Test
    fun `restoring another chat keeps the Undo`() {
        val deleted = Conversation.ofId(Uuid.random())
        assertSame(deleted, undoAfterBinRestore(deleted, restoredId = Uuid.random()))
        assertNull(undoAfterBinRestore(null, restoredId = deleted.id))
    }

    @Test
    fun `Undo on the empty chat that replaced the deleted one reopens the restored chat`() {
        val standIn = Conversation.ofId(Uuid.random(), newConversation = true)
        assertTrue(undoOpensRestoredChat(standIn))
    }

    @Test
    fun `a stand-in holding only the assistant's preset greeting still reopens the restored chat`() {
        val greeting = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Hello, I'm Leonie.")))
        val standIn = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode(messages = listOf(greeting))), newConversation = true)
        assertTrue(undoOpensRestoredChat(standIn))
    }

    @Test
    fun `a stand-in holding an in-app preset pair still reopens the restored chat`() {
        val ask = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Who are you?")))
        val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("I'm Dana, your planner.")))
        val presets = listOf(ask, answer)
        val standIn = Conversation.ofId(
            Uuid.random(),
            messages = presets.map { MessageNode(messages = listOf(it)) },
            newConversation = true,
        )
        assertTrue(undoOpensRestoredChat(standIn, presets))
        val reading = Conversation.ofId(
            Uuid.random(),
            messages = (presets + UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Plan Friday")))).map { MessageNode(messages = listOf(it)) },
        )
        assertFalse("a chat with his own words after the presets stays open", undoOpensRestoredChat(reading, presets))
    }

    @Test
    fun `Undo on a chat he is reading leaves him there`() {
        val hello = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Hi Sam, are we still on for Friday?")))
        val reading = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode(messages = listOf(hello))))
        assertFalse(undoOpensRestoredChat(reading))
    }
}
