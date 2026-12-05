package me.rerere.common.backoff

import org.junit.Assert.assertEquals
import org.junit.Test

class BackoffTest {

    @Test
    fun `first attempt uses the base delay`() {
        assertEquals(2_000L, exponentialBackoffMs(1, 2_000L, 60_000L))
    }

    @Test
    fun `each attempt doubles until the cap`() {
        assertEquals(4_000L, exponentialBackoffMs(2, 2_000L, 60_000L))
        assertEquals(8_000L, exponentialBackoffMs(3, 2_000L, 60_000L))
        assertEquals(60_000L, exponentialBackoffMs(6, 2_000L, 60_000L))
        // Far beyond the cap: still capped, no overflow.
        assertEquals(60_000L, exponentialBackoffMs(64, 2_000L, 60_000L))
        assertEquals(60_000L, exponentialBackoffMs(Int.MAX_VALUE, 2_000L, 60_000L))
    }

    @Test
    fun `no failures means no delay`() {
        assertEquals(0L, exponentialBackoffMs(0, 2_000L, 60_000L))
        assertEquals(0L, exponentialBackoffMs(-3, 2_000L, 60_000L))
    }

    @Test
    fun `a base above the cap starts at the cap`() {
        assertEquals(1_000L, exponentialBackoffMs(1, 5_000L, 1_000L))
        assertEquals(1_000L, exponentialBackoffMs(3, 5_000L, 1_000L))
    }
}
