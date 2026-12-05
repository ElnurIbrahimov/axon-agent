package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model search finds a model by its name, its id or its provider, with every word matching. */
class ModelSearchTest {

    @Test
    fun `a model is found by name, id or provider`() {
        assertTrue(matchesModelSearch("DeepSeek V4", "deepseek-flash", "DeepSeek", "flash"))
        assertTrue(matchesModelSearch("Chat model", "gpt-5.5", "OpenAI", "openai"))
        assertTrue(matchesModelSearch("Chat model", "gpt-5.5", "OpenAI", ""))
    }

    @Test
    fun `every word must match somewhere`() {
        assertTrue(matchesModelSearch("MiniMax M3", "minimax-m3", "MiniMax", "minimax m3"))
        assertFalse(matchesModelSearch("MiniMax M3", "minimax-m3", "MiniMax", "minimax opus"))
    }
}
