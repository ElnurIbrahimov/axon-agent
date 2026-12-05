package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C5 - a running steps line says what the model is thinking now, one finished sentence at a time. */
class LiveThoughtTest {

    private fun thinking(text: String, finished: Boolean = false) = ThinkingStep.ReasoningStep(
        UIMessagePart.Reasoning(
            reasoning = text,
            finishedAt = if (finished) kotlin.time.Clock.System.now() else null,
        )
    )

    private val search = ThinkingStep.ToolStep(UIMessagePart.Tool(toolCallId = "c1", toolName = "search_web", input = "{}"))

    @Test
    fun `the last finished sentence is the thought, not the one being written`() {
        val steps = listOf(search, thinking("Okay, the user wants prices. Let me compare the two sh"))
        assertEquals("Okay, the user wants prices.", steps.liveThought())
    }

    @Test
    fun `the thought changes only when a sentence ends`() {
        val words = "Okay, the user wants prices. Let me compare the two shops by delivery time.".split(" ")
        val thoughts = (1..words.size).map { n ->
            listOf(thinking(words.take(n).joinToString(" ") + " ")).liveThought()
        }.distinct()
        assertEquals(listOf(null, "Okay, the user wants prices.", "Let me compare the two shops by delivery time."), thoughts)
    }

    @Test
    fun `a line break ends a thought and markdown marks are dropped`() {
        val steps = listOf(thinking("**Plan**\n- Check the `cache` first\nThen"))
        assertEquals("Check the cache first", steps.liveThought())
    }

    @Test
    fun `finished thinking offers its last sentence`() {
        assertEquals("So the answer is 42", listOf(thinking("Adding up. So the answer is 42", finished = true)).liveThought())
    }

    @Test
    fun `full-width sentence ends count without a space`() {
        assertEquals("先看看缓存。", listOf(thinking("先看看缓存。然后")).liveThought())
    }

    @Test
    fun `a long sentence is cut short with an ellipsis`() {
        val long = "word ".repeat(60).trim() + ". Next"
        val thought = listOf(thinking(long)).liveThought(maxChars = 40)!!
        assertEquals(40, thought.length)
        assertTrue(thought.endsWith("…"))
    }

    @Test
    fun `no thought when the newest step is a tool or nothing has ended`() {
        assertNull(listOf(thinking("Done thinking. "), search).liveThought())
        assertNull(listOf(thinking("Still going")).liveThought())
        assertNull(listOf(thinking("\n\n")).liveThought())
        assertNull(emptyList<ThinkingStep>().liveThought())
    }
}
