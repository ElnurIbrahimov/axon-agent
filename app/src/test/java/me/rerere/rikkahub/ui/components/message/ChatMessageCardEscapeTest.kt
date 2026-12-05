package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A team at work is drawn in the reply, never folded into the steps; while it waits for his OK it
 * stays a step, where the approval card lives.
 */
class ChatMessageCardEscapeTest {

    private val input = """{"tasks":[{"agent":"Scout","task":"Find papers"},{"agent":"Skeptic","task":"Check them"}]}"""

    private fun dispatch(
        state: ToolApprovalState,
        started: Long? = null,
        output: String? = null,
        name: String = "subagent_dispatch",
    ) = UIMessagePart.Tool(
        toolCallId = "call-1",
        toolName = name,
        input = input,
        output = output?.let { listOf(UIMessagePart.Text(it)) }.orEmpty(),
        approvalState = state,
        executionStartedAt = started,
    )

    private fun search() = UIMessagePart.Tool(
        toolCallId = "call-0",
        toolName = "search_web",
        input = """{"query":"x"}""",
        output = listOf(UIMessagePart.Text("{}")),
    )

    private fun blocksOf(vararg parts: UIMessagePart) = parts.toList().groupMessageParts(foldNarration = true)

    private fun cardIn(blocks: List<MessagePartBlock>): Boolean =
        blocks.any { it is MessagePartBlock.ContentBlock && (it.part as? UIMessagePart.Tool)?.toolName == "subagent_dispatch" }

    private fun stepIn(blocks: List<MessagePartBlock>): Boolean =
        blocks.filterIsInstance<MessagePartBlock.ThinkingBlock>()
            .any { block -> block.steps.any { (it as? ThinkingStep.ToolStep)?.tool?.toolName == "subagent_dispatch" } }

    @Test
    fun `an approved dispatch is a content block, running or done`() {
        val running = blocksOf(search(), UIMessagePart.Text("On it."), dispatch(ToolApprovalState.Approved))
        assertTrue(cardIn(running))
        assertFalse(stepIn(running))
        val done = blocksOf(search(), dispatch(ToolApprovalState.Approved, output = """{"team":"call-1","status":"done","members":[]}"""))
        assertTrue(cardIn(done))
        assertFalse(stepIn(done))
    }

    @Test
    fun `a chat grant's dispatch is a card once it starts, a step while it streams in`() {
        assertTrue(cardIn(blocksOf(search(), dispatch(ToolApprovalState.Auto, started = 1_000L))))
        assertTrue(cardIn(blocksOf(dispatch(ToolApprovalState.Auto, output = """{"team":"call-1","members":[]}"""))))
        val streaming = blocksOf(search(), dispatch(ToolApprovalState.Auto))
        assertFalse(cardIn(streaming))
        assertTrue(stepIn(streaming))
    }

    @Test
    fun `a pending or denied dispatch stays in the steps`() {
        val pending = blocksOf(search(), dispatch(ToolApprovalState.Pending))
        assertFalse(cardIn(pending))
        assertTrue(stepIn(pending))
        val denied = blocksOf(search(), dispatch(ToolApprovalState.Denied("no")))
        assertFalse(cardIn(denied))
        assertTrue(stepIn(denied))
    }

    @Test
    fun `the card keeps its place and the answer after it stays the answer`() {
        val parts = listOf(search(), UIMessagePart.Text("Let me get the team on it."), dispatch(ToolApprovalState.Approved, output = "{}"), UIMessagePart.Text("Here is what they found."))
        val blocks = parts.groupMessageParts(foldNarration = true)
        val content = blocks.filterIsInstance<MessagePartBlock.ContentBlock>().map { it.index }
        assertEquals("the card (2) and the answer (3) are content", listOf(2, 3), content.filter { it >= 2 })
        assertTrue(cardIn(blocks))
        // Another tool's step never escapes.
        assertTrue(blocks.filterIsInstance<MessagePartBlock.ThinkingBlock>().any { b -> b.steps.any { (it as? ThinkingStep.ToolStep)?.tool?.toolName == "search_web" } })
    }

    @Test
    fun `only the dispatch tool escapes`() {
        val other = dispatch(ToolApprovalState.Approved, name = "subagent_get")
        assertFalse(other.isCardPart())
        assertTrue(dispatch(ToolApprovalState.Approved).isCardPart())
    }
}
