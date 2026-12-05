package me.rerere.rikkahub.service

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/** Getting a stopped reply ready to be continued, and adding its first part's usage back after. */
class ContinuationPrepTest {

    private val q = UIMessage.user("q")
    private val partial = UIMessage.assistant("half").copy(
        stopReason = "truncated",
        usage = TokenUsage(promptTokens = 100, completionTokens = 40),
    )
    private val chat = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(q, partial).map(MessageNode::of))

    @Test
    fun `the stopped reply loses its mark and keeps its usage aside`() {
        val prepared = prepareContinuation(chat, partial.id)!!
        val reply = prepared.conversation.currentMessages.last()
        assertNull(reply.stopReason)
        assertNull(reply.usage)
        assertEquals(40, prepared.priorUsage?.completionTokens)
    }

    @Test
    fun `only the last reply can be continued`() {
        val later = chat.copy(messageNodes = chat.messageNodes + MessageNode.of(UIMessage.user("next")))
        assertNull(prepareContinuation(later, partial.id))
    }

    @Test
    fun `a reply waiting on a tool call is not continued`() {
        val waiting = partial.copy(parts = partial.parts + UIMessagePart.Tool(toolCallId = "t1", toolName = "search_web", input = "{}"))
        val withTool = chat.copy(messageNodes = listOf(q, waiting).map(MessageNode::of))
        assertNull(prepareContinuation(withTool, waiting.id))
    }

    @Test
    fun `the first part's usage is added to the rest`() {
        val continued = chat.copy(
            messageNodes = listOf(q, partial.copy(usage = TokenUsage(promptTokens = 140, completionTokens = 60))).map(MessageNode::of),
        )
        val total = continued.withContinuedUsage(partial.id, TokenUsage(promptTokens = 100, completionTokens = 40))
        assertEquals(100, total.currentMessages.last().usage?.completionTokens)
    }
}
