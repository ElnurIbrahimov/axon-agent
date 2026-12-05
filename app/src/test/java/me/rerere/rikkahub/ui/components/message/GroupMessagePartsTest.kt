package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [groupMessageParts] — the pure helper that splits a message's
 * part list into renderable blocks (consecutive Reasoning/Tool parts collapse
 * into a single ThinkingBlock, everything else becomes a ContentBlock).
 */
class GroupMessagePartsTest {

    private fun text(s: String) = UIMessagePart.Text(s)
    private fun reasoning(s: String) = UIMessagePart.Reasoning(reasoning = s)
    private fun tool(id: String) = UIMessagePart.Tool(toolCallId = id, toolName = "t", input = "{}")

    @Test
    fun `empty list produces no blocks`() {
        assertTrue(emptyList<UIMessagePart>().groupMessageParts().isEmpty())
    }

    @Test
    fun `single text part becomes one content block preserving index`() {
        val result = listOf(text("hello")).groupMessageParts()
        assertEquals(1, result.size)
        val block = result[0] as MessagePartBlock.ContentBlock
        assertEquals(0, block.index)
        assertEquals(text("hello"), block.part)
    }

    @Test
    fun `consecutive reasoning and tool parts collapse into one thinking block`() {
        val result = listOf(
            reasoning("think a"),
            tool("call-1"),
            reasoning("think b"),
        ).groupMessageParts()

        assertEquals(1, result.size)
        val block = result[0] as MessagePartBlock.ThinkingBlock
        assertEquals(3, block.steps.size)
        assertTrue(block.steps[0] is ThinkingStep.ReasoningStep)
        assertTrue(block.steps[1] is ThinkingStep.ToolStep)
        assertTrue(block.steps[2] is ThinkingStep.ReasoningStep)
    }

    @Test
    fun `content part flushes pending thinking steps before it`() {
        val result = listOf(
            reasoning("think"),
            tool("call-1"),
            text("answer"),
        ).groupMessageParts()

        assertEquals(2, result.size)
        val thinking = result[0] as MessagePartBlock.ThinkingBlock
        assertEquals(2, thinking.steps.size)
        val content = result[1] as MessagePartBlock.ContentBlock
        assertEquals(text("answer"), content.part)
        // index is the original position in the source list
        assertEquals(2, content.index)
    }

    @Test
    fun `thinking blocks separated by content do not merge`() {
        val result = listOf(
            reasoning("first"),
            text("middle"),
            reasoning("second"),
        ).groupMessageParts()

        assertEquals(3, result.size)
        assertTrue(result[0] is MessagePartBlock.ThinkingBlock)
        assertTrue(result[1] is MessagePartBlock.ContentBlock)
        assertTrue(result[2] is MessagePartBlock.ThinkingBlock)
        assertEquals(1, (result[0] as MessagePartBlock.ThinkingBlock).steps.size)
        assertEquals(1, (result[2] as MessagePartBlock.ThinkingBlock).steps.size)
    }

    @Test
    fun `content block indices reflect original positions across mixed parts`() {
        val result = listOf(
            text("a"),       // index 0
            reasoning("r"),  // grouped
            text("b"),       // index 2
            text("c"),       // index 3
        ).groupMessageParts()

        assertEquals(4, result.size)
        assertEquals(0, (result[0] as MessagePartBlock.ContentBlock).index)
        assertTrue(result[1] is MessagePartBlock.ThinkingBlock)
        assertEquals(2, (result[2] as MessagePartBlock.ContentBlock).index)
        assertEquals(3, (result[3] as MessagePartBlock.ContentBlock).index)
    }

    @Test
    fun `trailing thinking steps are flushed at end of list`() {
        val result = listOf(
            text("intro"),
            reasoning("tail thought"),
        ).groupMessageParts()

        assertEquals(2, result.size)
        assertTrue(result[0] is MessagePartBlock.ContentBlock)
        assertTrue(result[1] is MessagePartBlock.ThinkingBlock)
    }

    // ---- One answer per turn (foldNarration = true, assistant messages in the chat) ----

    private fun webviewText(s: String) = UIMessagePart.Text(
        s,
        metadata = kotlinx.serialization.json.buildJsonObject {
            put("rikkahub.webview", kotlinx.serialization.json.buildJsonObject {
                put("url", kotlinx.serialization.json.JsonPrimitive("https://example.com"))
            })
        },
    )

    private fun MessagePartBlock.stepKinds(): List<String> =
        (this as MessagePartBlock.ThinkingBlock).steps.map {
            when (it) {
                is ThinkingStep.ReasoningStep -> "reasoning"
                is ThinkingStep.ToolStep -> "tool:" + it.tool.toolCallId
                is ThinkingStep.ServerToolStep -> "server"
                is ThinkingStep.NarrationStep -> "say:" + it.text.text
            }
        }

    @Test
    fun `narration between tool calls folds into one block and the last text is the answer`() {
        val result = listOf(
            text("on it"),
            tool("c1"),
            text("checking more"),
            tool("c2"),
            text("here is your brief"),
        ).groupMessageParts(foldNarration = true)

        assertEquals(2, result.size)
        assertEquals(listOf("say:on it", "tool:c1", "say:checking more", "tool:c2"), result[0].stepKinds())
        assertEquals(text("here is your brief"), (result[1] as MessagePartBlock.ContentBlock).part)
    }

    @Test
    fun `an answer followed by a trailing tool stays visible`() {
        val result = listOf(
            text("let me look"),
            tool("c1"),
            text("the answer"),
            tool("save-memory"),
        ).groupMessageParts(foldNarration = true)

        assertEquals(2, result.size)
        assertEquals(listOf("say:let me look", "tool:c1", "tool:save-memory"), result[0].stepKinds())
        assertEquals(text("the answer"), (result[1] as MessagePartBlock.ContentBlock).part)
        assertEquals(2, (result[1] as MessagePartBlock.ContentBlock).index)
    }

    @Test
    fun `a message without steps is unchanged when folding`() {
        val parts = listOf(text("a"), UIMessagePart.Image(url = "file://x.png"), text("b"))
        assertEquals(parts.groupMessageParts(), parts.groupMessageParts(foldNarration = true))
    }

    @Test
    fun `images between steps keep their place after the block`() {
        val image = UIMessagePart.Image(url = "file://chart.png")
        val result = listOf(
            text("looking"),
            tool("c1"),
            image,
            tool("c2"),
            text("done"),
        ).groupMessageParts(foldNarration = true)

        assertEquals(3, result.size)
        assertEquals(listOf("say:looking", "tool:c1", "tool:c2"), result[0].stepKinds())
        assertEquals(image, (result[1] as MessagePartBlock.ContentBlock).part)
        assertEquals(text("done"), (result[2] as MessagePartBlock.ContentBlock).part)
    }

    @Test
    fun `reasoning then answer folds exactly as before`() {
        val parts = listOf(reasoning("hmm"), text("answer"))
        assertEquals(parts.groupMessageParts(), parts.groupMessageParts(foldNarration = true))
    }

    // ---- Calm agent turns (turnRunning) ----

    private val longAnswer = "Here is what I found. " + "The second source agrees with the first on every figure. ".repeat(6)

    private fun List<MessagePartBlock>.shownTextIndices(): Set<Int> =
        filterIsInstance<MessagePartBlock.ContentBlock>()
            .filter { (it.part as? UIMessagePart.Text)?.text?.isNotBlank() == true }
            .map { it.index }
            .toSet()

    @Test
    fun `a running turn never removes a shown text block`() {
        // A DeepSeek-style agent turn, snapshot by snapshot as it streams in.
        val search = tool("search")
        val open = tool("open")
        val snapshots = listOf(
            listOf(text("Let me")),
            listOf(text("Let me search for that.")),
            listOf(text("Let me search for that."), search),
            listOf(text("Let me search for that."), search, reasoning("Two results; the second")),
            listOf(text("Let me search for that."), search, reasoning("Two results; the second looks right.")),
            listOf(text("Let me search for that."), search, reasoning("Two results."), text("Checking the second one.")),
            listOf(text("Let me search for that."), search, reasoning("Two results."), text("Checking the second one."), open),
            listOf(text("Let me search for that."), search, reasoning("Two results."), text("Checking the second one."), open, text("Here")),
            listOf(text("Let me search for that."), search, reasoning("Two results."), text("Checking the second one."), open, text(longAnswer)),
        )

        val seen = mutableSetOf<Int>()
        snapshots.forEachIndexed { t, parts ->
            val blocks = parts.groupMessageParts(foldNarration = true, turnRunning = true)
            val shown = blocks.shownTextIndices()
            assertTrue("t$t removed ${seen - shown}", shown.containsAll(seen))
            seen += shown
            // The steps stay ONE block, in one place, while the turn runs.
            assertTrue("t$t", blocks.count { it is MessagePartBlock.ThinkingBlock } <= 1)
        }

        // The turn ends: the two short sentences fold into the steps once; the answer stays.
        val settled = snapshots.last().groupMessageParts(foldNarration = true, turnRunning = false)
        assertEquals(setOf(5), settled.shownTextIndices())
        assertEquals(
            listOf("say:Let me search for that.", "tool:search", "reasoning", "say:Checking the second one.", "tool:open"),
            settled[0].stepKinds(),
        )
    }

    @Test
    fun `answer, tool, short closing line keeps the answer visible`() {
        val result = listOf(
            text(longAnswer),
            tool("save-memory"),
            text("Saved."),
        ).groupMessageParts(foldNarration = true)

        assertEquals(setOf(0, 2), result.shownTextIndices())
        assertEquals(text(longAnswer), (result[0] as MessagePartBlock.ContentBlock).part)
        assertEquals(listOf("tool:save-memory"), result[1].stepKinds())
        assertEquals(text("Saved."), (result[2] as MessagePartBlock.ContentBlock).part)
    }

    @Test
    fun `only short text between steps folds as narration`() {
        val atLimit = "x".repeat(NARRATION_MAX_CHARS)
        val overLimit = "y".repeat(NARRATION_MAX_CHARS + 1)
        val result = listOf(
            text(atLimit),
            tool("c1"),
            text(overLimit),
            tool("c2"),
            text("done"),
        ).groupMessageParts(foldNarration = true)

        assertEquals(setOf(2, 4), result.shownTextIndices())
        assertEquals(listOf("say:$atLimit", "tool:c1", "tool:c2"), result[0].stepKinds())
    }

    @Test
    fun `a running turn holds its steps in one block at the first step`() {
        val parts = listOf(text("on it"), tool("c1"), text("checking more"), tool("c2"))
        val running = parts.groupMessageParts(foldNarration = true, turnRunning = true)

        assertEquals(3, running.size)
        assertEquals(text("on it"), (running[0] as MessagePartBlock.ContentBlock).part)
        assertEquals(listOf("tool:c1", "tool:c2"), running[1].stepKinds())
        assertEquals(text("checking more"), (running[2] as MessagePartBlock.ContentBlock).part)
        // The default (history, export) is the settled layout.
        assertEquals(parts.groupMessageParts(foldNarration = true, turnRunning = false), parts.groupMessageParts(foldNarration = true))
    }

    @Test
    fun `the steps read as working while a step is the newest part`() {
        assertTrue(listOf(text("on it"), tool("c1"), text("checking"), reasoning("hmm")).stepsAreNewest())
        assertTrue(listOf(tool("c1"), text("")).stepsAreNewest())
        assertTrue(!listOf(tool("c1"), text("the answer")).stepsAreNewest())
        assertTrue(!emptyList<UIMessagePart>().stepsAreNewest())
    }

    @Test
    fun `when the turn ends folded text keeps its slot, not shown, and the rest keep theirs`() {
        val parts = listOf(text("Let me check."), tool("c1"), text(longAnswer))
        val running = parts.groupMessageParts(foldNarration = true, turnRunning = true)
        val settled = parts.groupMessageParts(foldNarration = true, turnRunning = false)

        val drawn = drawnBlocks(running, settled)

        assertEquals(listOf(false, true, true), drawn.map { it.shown })
        assertEquals(0, (drawn[0].block as MessagePartBlock.ContentBlock).index)
        assertTrue(drawn[1].block === settled[0])
        assertTrue(drawn[2].block === settled[1])
        // Never ran here (history): drawn exactly as settled.
        assertEquals(settled, drawnBlocks(null, settled).map { it.block })
        assertTrue(drawnBlocks(null, settled).all { it.shown })
    }

    @Test
    fun `layouts that do not line up are drawn as settled`() {
        val image = UIMessagePart.Image(url = "file://chart.png")
        // The folded sentence sits above an image that stays: the settled steps line moves above the
        // image, so keeping the old slots would draw a different order than a fresh screen does.
        val parts = listOf(text("looking"), image, tool("c1"), text("done"))
        val running = parts.groupMessageParts(foldNarration = true, turnRunning = true)
        val settled = parts.groupMessageParts(foldNarration = true, turnRunning = false)

        val drawn = drawnBlocks(running, settled)

        assertEquals(settled, drawn.map { it.block })
        assertTrue(drawn.all { it.shown })
    }

    @Test
    fun `skill webview cards and blank text never become narration`() {
        val card = webviewText("card")
        val result = listOf(
            card,
            text(""),
            tool("c1"),
            text("done"),
        ).groupMessageParts(foldNarration = true)

        assertEquals(card, (result[0] as MessagePartBlock.ContentBlock).part)
        assertEquals(listOf("tool:c1"), result[1].stepKinds())
        assertEquals(text("done"), (result[2] as MessagePartBlock.ContentBlock).part)
    }
}
