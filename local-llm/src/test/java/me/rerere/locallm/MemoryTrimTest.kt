package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * From Android 14 the request to give memory back comes at every switch to another app: a warm
 * chat that gave its model back each time was read again from the start at its next turn.
 */
class MemoryTrimTest {

    private val minute = 60_000L

    @Test
    fun `without a warm chat the memory goes now`() {
        assertEquals(0L, MemoryTrim.releaseDelayMs(holdsChat = false, remainingHoldMs = 14 * minute))
    }

    @Test
    fun `a warm chat keeps its model at most five more minutes, never longer than its hold`() {
        assertEquals(5 * minute, MemoryTrim.releaseDelayMs(holdsChat = true, remainingHoldMs = 14 * minute))
        assertEquals("a hold ending sooner keeps its end", 2 * minute, MemoryTrim.releaseDelayMs(holdsChat = true, remainingHoldMs = 2 * minute))
        assertEquals(0L, MemoryTrim.releaseDelayMs(holdsChat = true, remainingHoldMs = -1))
        assertEquals(MemoryTrim.WARM_CHAT_GRACE_MS, 5 * minute)
    }
}
