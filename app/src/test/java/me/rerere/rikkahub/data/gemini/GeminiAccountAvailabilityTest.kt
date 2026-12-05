package me.rerere.rikkahub.data.gemini

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C39b (L04-F1) - the Gemini account picker used to hand out quota-exhausted
 * accounts (the pool ignored [GeminiAccount.usage]); Codex and Grok already skip them.
 */
class GeminiAccountAvailabilityTest {

    private fun account(
        enabled: Boolean = true,
        status: GeminiTokenStatus = GeminiTokenStatus.AVAILABLE,
        usage: GeminiUsageSnapshot? = null,
    ) = GeminiAccount(
        id = "acc-1",
        name = "Account",
        projectId = "proj-1",
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = Long.MAX_VALUE,
        enabled = enabled,
        tokenStatus = status,
        usage = usage,
    )

    @Test
    fun `plain enabled account is available`() {
        assertTrue(account().isAvailable())
    }

    @Test
    fun `exhausted daily window with a future reset is unavailable`() {
        val now = 1_700_000_000_000L
        val usage = GeminiUsageSnapshot(daily = GeminiUsageWindow(remainingFraction = 0.0, resetsAt = now / 1000 + 3600))
        assertFalse(account(usage = usage).isAvailable(nowMillis = now))
    }

    @Test
    fun `exhausted window whose reset has passed is available again`() {
        val now = 1_700_000_000_000L
        val usage = GeminiUsageSnapshot(daily = GeminiUsageWindow(remainingFraction = 0.0, resetsAt = now / 1000 - 60))
        assertTrue(account(usage = usage).isAvailable(nowMillis = now))
    }

    @Test
    fun `exhausted weekly window is also respected`() {
        val now = 1_700_000_000_000L
        val usage = GeminiUsageSnapshot(weekly = GeminiUsageWindow(remainingFraction = 0.0, resetsAt = now / 1000 + 3600))
        assertFalse(account(usage = usage).isAvailable(nowMillis = now))
    }

    @Test
    fun `remaining quota keeps the account available`() {
        val now = 1_700_000_000_000L
        val usage = GeminiUsageSnapshot(daily = GeminiUsageWindow(remainingFraction = 0.4, resetsAt = now / 1000 + 3600))
        assertTrue(account(usage = usage).isAvailable(nowMillis = now))
    }

    @Test
    fun `disabled or invalid accounts stay unavailable`() {
        assertFalse(account(enabled = false).isAvailable())
        assertFalse(account(status = GeminiTokenStatus.INVALID).isAvailable())
    }
}
