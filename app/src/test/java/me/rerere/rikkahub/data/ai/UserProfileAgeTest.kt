package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L04-7 - the profile is the only injected block that carried no age signal,
 * while the job that refreshes it could be switched off by turning memory extraction off.
 */
class UserProfileAgeTest {

    private val dayMs = 24L * 60 * 60 * 1000
    private val now = 1_760_000_000_000L

    @Test
    fun `a fresh profile carries no date`() {
        val block = buildUserProfilePrompt("Lives in Baku.", updatedAt = now - dayMs, nowMs = now)
        assertFalse(block.contains("as of"))
        assertTrue(block.contains("Lives in Baku."))
    }

    @Test
    fun `a stale profile says as of when it was last synthesised`() {
        val block = buildUserProfilePrompt("Lives in Baku.", updatedAt = now - 120 * dayMs, nowMs = now)
        assertTrue("expected an as-of stamp in: $block", block.contains("(as of "))
    }

    @Test
    fun `an unknown timestamp stays unstamped rather than inventing one`() {
        val block = buildUserProfilePrompt("Lives in Baku.", updatedAt = null, nowMs = now)
        assertFalse(block.contains("as of"))
    }

    @Test
    fun `a blank profile injects nothing at all`() {
        assertTrue(buildUserProfilePrompt("   ", updatedAt = now, nowMs = now).isEmpty())
        assertTrue(buildUserProfilePrompt(null).isEmpty())
    }
}
