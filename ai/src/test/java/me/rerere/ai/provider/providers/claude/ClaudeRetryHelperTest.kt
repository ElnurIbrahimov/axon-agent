package me.rerere.ai.provider.providers.claude

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** deep-10 02-F5 - the one-shot max_tokens retry gate. */
class ClaudeRetryHelperTest {

    @Test
    fun `a 400 naming max_tokens retries once`() {
        assertTrue(shouldRetryClaudeMaxTokens(400, """{"error":{"message":"max_tokens exceeds model output limit"}}"""))
        assertTrue(shouldRetryClaudeMaxTokens(400, "MAX_TOKENS too large"))
    }

    @Test
    fun `other failures never retry`() {
        assertFalse(shouldRetryClaudeMaxTokens(401, "max_tokens"))
        assertFalse(shouldRetryClaudeMaxTokens(400, "invalid api key"))
        assertFalse(shouldRetryClaudeMaxTokens(500, "overloaded_error"))
    }
}
