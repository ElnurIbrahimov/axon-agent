package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R3.1 - a message sent with Research or Deep tells the model to run deep_research. */
class ResearchDepthTransformerTest {

    @Test
    fun `a deep message is followed by a deep research instruction`() {
        val messages = listOf(UIMessage.user("compare heat pumps").copy(researchDepth = "deep"))
        val out = applyResearchDepth(messages)
        assertEquals(2, out.size)
        val note = out[1]
        assertTrue(note.isSynthetic)
        assertEquals(MessageRole.USER, note.role)
        assertTrue(note.toText().contains("deep_research"))
        assertTrue(note.toText().contains("\"deep\""))
        assertTrue("how the user wants the answer goes in instructions", note.toText().contains("\"instructions\""))
    }

    @Test
    fun `research asks for the standard depth`() {
        val out = applyResearchDepth(listOf(UIMessage.user("q").copy(researchDepth = "research")))
        assertTrue(out[1].toText().contains("\"standard\""))
    }

    @Test
    fun `only the latest user message carries the instruction`() {
        val messages = listOf(
            UIMessage.user("old question").copy(researchDepth = "deep"),
            UIMessage.assistant("report"),
            UIMessage.user("thanks, and point 2?"),
        )
        assertEquals(messages, applyResearchDepth(messages))
    }

    @Test
    fun `the instruction stays in place while the tool loop runs`() {
        val messages = listOf(
            UIMessage.user("q").copy(researchDepth = "research"),
            UIMessage.assistant("calling the tool"),
        )
        val out = applyResearchDepth(messages)
        assertEquals(3, out.size)
        assertTrue(out[1].isSynthetic)
        assertEquals("calling the tool", out[2].toText())
    }

    @Test
    fun `plain messages pass through unchanged`() {
        val messages = listOf(UIMessage.user("hi"))
        assertEquals(messages, applyResearchDepth(messages))
    }
}
