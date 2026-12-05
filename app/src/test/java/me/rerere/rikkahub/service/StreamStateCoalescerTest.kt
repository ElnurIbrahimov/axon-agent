package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M03 - the streaming state-apply coalescer's decision logic. */
class StreamStateCoalescerTest {

    @Test
    fun `the first chunk always applies`() {
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(nowMs = 1_000L))
    }

    @Test
    fun `chunks within the interval are skipped`() {
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(1_000L))
        assertFalse(coalescer.shouldApply(1_010L))
        assertFalse(coalescer.shouldApply(1_049L))
    }

    @Test
    fun `a chunk after the interval applies`() {
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(1_000L))
        assertTrue(coalescer.shouldApply(1_050L))
        assertTrue(coalescer.shouldApply(1_101L))
    }

    @Test
    fun `force applies within the interval and re-arms the clock`() {
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(1_000L))
        assertTrue(coalescer.shouldApply(1_010L, force = true))
        // The forced apply moved the clock: a normal chunk 10 ms later must wait.
        assertFalse(coalescer.shouldApply(1_020L))
        assertTrue(coalescer.shouldApply(1_060L))
    }

    @Test
    fun `a held chunk waits only until the interval since the last apply has passed`() {
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(1_000L))
        assertFalse(coalescer.shouldApply(1_010L))
        assertEquals(40L, coalescer.trailingDelayMs(1_010L))
        assertEquals(0L, coalescer.trailingDelayMs(1_080L))
    }

    @Test
    fun `the trailing flush counts as an apply`() {
        // It used to keep its own clock: a chunk right after it applied again 1 ms later.
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L)
        assertTrue(coalescer.shouldApply(1_000L))
        assertFalse(coalescer.shouldApply(1_010L))
        coalescer.markApplied(1_050L)
        assertFalse(coalescer.shouldApply(1_061L))
        assertTrue(coalescer.shouldApply(1_100L))
    }

    @Test
    fun `the coalescer reads the clock it is given`() {
        var now = 5_000L
        val coalescer = StreamStateCoalescer(minIntervalMs = 50L, clock = { now })
        assertTrue(coalescer.shouldApply())
        now = 5_020L
        assertFalse(coalescer.shouldApply())
        assertEquals(30L, coalescer.trailingDelayMs())
        now = 5_050L
        coalescer.markApplied()
        now = 5_060L
        assertFalse(coalescer.shouldApply())
    }

    @Test
    fun `the old double apply - a chunk right after a trailing flush waits`() {
        assertEquals(listOf(0L, 50L, 100L), applyTimes(listOf(0L, 10L, 61L)))
    }

    @Test
    fun `given chunk times, no two applies are closer than the interval and the last chunk lands`() {
        val bursty = buildList {
            var t = 0L
            repeat(40) { round ->
                repeat(1 + round % 7) { add(t); t += 3 }
                t += if (round % 5 == 0) 400 else 17 + round % 11
            }
        }
        listOf(bursty, List(200) { it * 12L }, List(50) { it * 61L }).forEach { chunks ->
            val applies = applyTimes(chunks)
            applies.zipWithNext().forEach { (a, b) -> assertTrue("applies at $a and $b", b - a >= 50L) }
            assertTrue("the last chunk is applied", applies.last() >= chunks.last())
        }
    }

    /**
     * The collector's use of the coalescer: apply when it says so, otherwise hold the newest chunk
     * for a trailing flush that waits [StreamStateCoalescer.trailingDelayMs] and counts as an apply.
     */
    private fun applyTimes(chunkTimes: List<Long>, interval: Long = 50L): List<Long> {
        var now = 0L
        val coalescer = StreamStateCoalescer(minIntervalMs = interval, clock = { now })
        val applies = mutableListOf<Long>()
        var trailingAt: Long? = null
        fun runTrailingUpTo(t: Long) {
            val at = trailingAt ?: return
            if (at > t) return
            now = at
            coalescer.markApplied()
            applies += at
            trailingAt = null
        }
        for (t in chunkTimes) {
            runTrailingUpTo(t)
            now = t
            if (coalescer.shouldApply()) {
                trailingAt = null
                applies += t
            } else if (trailingAt == null) {
                trailingAt = t + coalescer.trailingDelayMs()
            }
        }
        runTrailingUpTo(Long.MAX_VALUE)
        return applies
    }
}
