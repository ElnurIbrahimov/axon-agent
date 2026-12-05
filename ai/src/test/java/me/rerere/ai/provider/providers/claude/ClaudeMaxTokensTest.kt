package me.rerere.ai.provider.providers.claude

import org.junit.Assert.assertEquals
import org.junit.Test

/** Audit 2026-10-18 P2.3.4 - default max_tokens derives from the model context window. */
class ClaudeMaxTokensTest {

    @Test
    fun `known context windows map to a quarter of the window`() {
        assertEquals(50_000, claudeDefaultMaxTokens(200_000))
        assertEquals(16_000, claudeDefaultMaxTokens(64_000))
        assertEquals(64_000, claudeDefaultMaxTokens(1_000_000)) // clamped
        assertEquals(1_024, claudeDefaultMaxTokens(2_000)) // floored
    }

    @Test
    fun `unknown or invalid context keeps the conservative default`() {
        assertEquals(16_000, claudeDefaultMaxTokens(null))
        assertEquals(16_000, claudeDefaultMaxTokens(0))
        assertEquals(16_000, claudeDefaultMaxTokens(-1))
    }
}
