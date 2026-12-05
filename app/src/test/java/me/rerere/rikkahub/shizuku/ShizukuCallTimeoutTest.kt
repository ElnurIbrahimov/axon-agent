package me.rerere.rikkahub.shizuku

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Shizuku command whose binder call is stuck in the remote process: the call ignores interrupts,
 * so the old runInterruptible bound waited for it to return and the tool hung. The call now runs
 * detached and the wait ends at the timeout.
 */
class ShizukuCallTimeoutTest {

    /** Blocks for [ms] the way a stuck binder transaction does: interrupts are ignored. */
    private fun stuckFor(ms: Long): String {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                // A native binder wait does not notice the interrupt either.
            }
        }
        return "late"
    }

    @Test
    fun `a stuck call gives up at the timeout`() = runBlocking {
        val started = System.currentTimeMillis()
        val result = ShizukuManager.callDetached(200L) { stuckFor(3_000L) }
        val waited = System.currentTimeMillis() - started

        assertEquals(null, result)
        assertTrue("waited $waited ms for a 200 ms timeout", waited < 1_500L)
    }

    @Test
    fun `a call that answers in time returns its answer`() = runBlocking {
        assertEquals("ok", ShizukuManager.callDetached(2_000L) { "ok" })
    }
}
