package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Companion reach-out round - the success notification's preview line. Pure-function
 * suite; the builder wiring is source-scanned in [SuccessNotificationWiringTest].
 */
class CompletionSnippetTest {

    private fun msg(role: MessageRole, vararg texts: String) =
        UIMessage(role = role, parts = texts.map { UIMessagePart.Text(it) })

    private fun conversation(vararg nodes: MessageNode) =
        Conversation(assistantId = Uuid.random(), messageNodes = nodes.toList())

    @Test
    fun `null conversation and assistant-less conversations produce no snippet`() {
        assertNull(completionSnippet(null))
        assertNull(
            completionSnippet(
                conversation(MessageNode.of(msg(MessageRole.USER, "hi")))
            )
        )
    }

    @Test
    fun `last assistant text is collapsed and trimmed`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.USER, "task")),
            MessageNode.of(msg(MessageRole.ASSISTANT, "  line one\n\nline   two  ")),
        )

        assertEquals("line one line two", completionSnippet(conv))
    }

    @Test
    fun `multi-part assistant message joins text parts`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.ASSISTANT, "part one", "part two")),
        )

        assertEquals("part one part two", completionSnippet(conv))
    }

    @Test
    fun `long text is capped and ends with an ellipsis`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.ASSISTANT, "x".repeat(400))),
        )

        val snippet = completionSnippet(conv)!!
        assertEquals(161, snippet.length)
        assertTrue(snippet.endsWith("\u2026"))
    }

    @Test
    fun `short text is returned verbatim`() {
        val conv = conversation(
            MessageNode.of(msg(MessageRole.ASSISTANT, "done - 3 sources cited")),
        )

        assertEquals("done - 3 sources cited", completionSnippet(conv))
    }
}
