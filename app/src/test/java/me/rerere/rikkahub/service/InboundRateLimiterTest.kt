package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 7.4 - inbound burst limiter: allow up to the cap, notify once, then silence;
 * the window rolls over; chats are isolated.
 */
class InboundRateLimiterTest {

    @Test
    fun `allows to the cap then notifies once then silences`() {
        var now = 1_000_000L
        val limiter = InboundRateLimiter(maxPerWindow = 3, windowMs = 60_000L, now = { now })
        repeat(3) { assertEquals(InboundRateLimiter.Decision.ALLOW, limiter.check(1L)) }
        assertEquals(InboundRateLimiter.Decision.DENY_NOTIFY, limiter.check(1L))
        assertEquals(InboundRateLimiter.Decision.DENY_SILENT, limiter.check(1L))
        assertEquals(InboundRateLimiter.Decision.DENY_SILENT, limiter.check(1L))
    }

    @Test
    fun `window rollover resets the bucket`() {
        var now = 0L
        val limiter = InboundRateLimiter(maxPerWindow = 1, windowMs = 1_000L, now = { now })
        assertEquals(InboundRateLimiter.Decision.ALLOW, limiter.check(7L))
        assertEquals(InboundRateLimiter.Decision.DENY_NOTIFY, limiter.check(7L))
        now += 1_000L
        assertEquals(InboundRateLimiter.Decision.ALLOW, limiter.check(7L))
        // After rollover the notify flag resets too.
        assertEquals(InboundRateLimiter.Decision.DENY_NOTIFY, limiter.check(7L))
    }

    @Test
    fun `chats are isolated`() {
        val limiter = InboundRateLimiter(maxPerWindow = 1, windowMs = 1_000L, now = { 0L })
        assertEquals(InboundRateLimiter.Decision.ALLOW, limiter.check(1L))
        assertEquals(InboundRateLimiter.Decision.DENY_NOTIFY, limiter.check(1L))
        assertEquals(InboundRateLimiter.Decision.ALLOW, limiter.check(2L))
        assertEquals(InboundRateLimiter.Decision.DENY_NOTIFY, limiter.check(2L))
    }
}
