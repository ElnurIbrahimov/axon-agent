package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Companion follow-up - assistant-first histories (stripped check-in conversations)
 * gain a request-only synthetic user turn so strict providers (Anthropic) accept them.
 * The filler never persists and is skipped by transformers like other synthetic parts.
 */
class LeadingUserFillerTest {

    private fun msg(role: MessageRole, text: String) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)))

    @Test
    fun `assistant-first history gains one leading synthetic user turn`() {
        val input = listOf(
            msg(MessageRole.ASSISTANT, "check-in message"),
            msg(MessageRole.USER, "the reply"),
        )
        val out = withLeadingUserIfNeeded(input)
        assertEquals(input.size + 1, out.size)
        assertEquals(MessageRole.USER, out.first().role)
        assertTrue("filler must carry the synthetic marker", out.first().isSynthetic)
        assertEquals(
            LEADING_USER_FILLER,
            (out.first().parts.first() as UIMessagePart.Text).text,
        )
        assertEquals("check-in message", (out[1].parts.first() as UIMessagePart.Text).text)
        assertEquals("the reply", (out[2].parts.first() as UIMessagePart.Text).text)
    }

    @Test
    fun `the filler goes after the system prompt, which always comes first in a request`() {
        // The real request starts with the SYSTEM message, so the old messages[0] check never
        // fired and assistant-first turns went out to Claude, which rejects them.
        val input = listOf(
            msg(MessageRole.SYSTEM, "you are axon"),
            msg(MessageRole.ASSISTANT, "check-in message"),
            msg(MessageRole.USER, "the reply"),
        )
        val out = withLeadingUserIfNeeded(input)
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER), out.map { it.role })
        assertTrue(out[1].isSynthetic)
        // A system-then-user request is left as it is.
        val userFirst = listOf(msg(MessageRole.SYSTEM, "s"), msg(MessageRole.USER, "hi"))
        assertSame(userFirst, withLeadingUserIfNeeded(userFirst))
    }

    @Test
    fun `user-first history is returned unchanged`() {
        val input = listOf(msg(MessageRole.USER, "hi"))
        assertSame(input, withLeadingUserIfNeeded(input))
    }

    @Test
    fun `empty history is returned unchanged`() {
        val input = emptyList<UIMessage>()
        assertSame(input, withLeadingUserIfNeeded(input))
    }
}
