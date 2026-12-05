package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.time.Clock

/**
 * The end of a reply closes open reasoning on every message of the chat. A message with nothing
 * open must come back as the same instance: the chat keeps a message's node (and the screen skips
 * redrawing it) only while the message is the same object.
 */
class FinishReasoningIdentityTest {

    private fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `a message with no open reasoning is returned as is`() {
        val plain = reply(UIMessagePart.Text("hello"))
        assertSame(plain, plain.finishReasoning())

        val closed = reply(UIMessagePart.Reasoning(reasoning = "thought", finishedAt = Clock.System.now()), UIMessagePart.Text("answer"))
        assertSame(closed, closed.finishReasoning())

        val user = UIMessage.user("question")
        assertSame(user, user.finishReasoning())
    }

    @Test
    fun `open reasoning is closed and the rest is kept`() {
        val text = UIMessagePart.Text("answer")
        val open = reply(UIMessagePart.Reasoning(reasoning = "thinking", finishedAt = null), text)
        val finished = open.finishReasoning()
        assertNotSame(open, finished)
        assertNotNull((finished.parts[0] as UIMessagePart.Reasoning).finishedAt)
        assertSame(text, finished.parts[1])
        assertEquals(open.id, finished.id)
    }
}
