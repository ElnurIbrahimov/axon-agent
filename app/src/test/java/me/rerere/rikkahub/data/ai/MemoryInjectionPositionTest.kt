package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 9.3 + 11.4 - memory/context injection position. The stable system prefix
 * (assistant + tools) must never carry per-turn volatility; the volatile block rides the
 * LAST user message so prefix-caching providers (DeepSeek et al) can match the whole
 * system + history prefix byte-for-byte across turns.
 */
class MemoryInjectionPositionTest {

    private val builder = SystemPromptBuilder()

    private fun user(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))
    private fun assistant(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    @Test
    fun `memory never reaches the cached system prefix`() {
        val (stable, volatile) = builder.buildSections(
            assistantPrompt = "ASSISTANT-PROMPT",
            memoryPrompt = "MEMORY-PROMPT",
            recentChatsPrompt = "CHATS-PROMPT",
            toolPrompts = listOf("TOOL-PROMPT"),
        )
        assertTrue(stable.contains("ASSISTANT-PROMPT"))
        assertTrue(stable.contains("TOOL-PROMPT"))
        assertFalse("memory must not leak into the cached prefix", stable.contains("MEMORY-PROMPT"))
        assertTrue(volatile.contains("MEMORY-PROMPT"))
        assertTrue(volatile.contains("CHATS-PROMPT"))
    }

    @Test
    fun `stable section is byte-identical across memory changes`() {
        val (stableA, _) = builder.buildSections(assistantPrompt = "A", memoryPrompt = "one")
        val (stableB, _) = builder.buildSections(assistantPrompt = "A", memoryPrompt = "two")
        assertTrue("memory churn must not touch the cached prefix", stableA == stableB)
    }

    // ---- Phase 11.4: the volatile block rides the LAST user message ----

    @Test
    fun `volatile block attaches to the last user message only`() {
        val first = user("first question")
        val history = listOf(
            UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("stable prefix"))),
            first,
            assistant("an answer"),
            user("second question"),
        )

        val out = injectVolatileTail(history, "MEMORY-BLOCK")

        assertEquals("no messages added or dropped", history.size, out.size)
        assertEquals("older user message must stay byte-identical", first, out[1])
        val lastParts = out[3].parts
        val contextPart = lastParts.first() as UIMessagePart.Text
        assertTrue("context block leads the last user message", contextPart.text.startsWith("<context>"))
        assertTrue(contextPart.text.contains("MEMORY-BLOCK"))
        assertTrue(contextPart.text.endsWith("</context>\n\n"))
        assertTrue(
            "the user's own text is preserved behind the block",
            lastParts.drop(1).any { it is UIMessagePart.Text && it.text == "second question" },
        )
    }

    @Test
    fun `blank block and user-less histories pass through unchanged`() {
        val history = listOf(assistant("only"))
        assertEquals(history, injectVolatileTail(history, "block"))
        assertEquals(history, injectVolatileTail(history, "   "))

        val withUser = listOf(user("q"))
        assertEquals(withUser, injectVolatileTail(withUser, ""))
    }
}
