package me.rerere.rikkahub.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stop joined every job with no bound, so a tool blocked in withContext(IO) (an OkHttp execute,
 * a JSch read) kept the chat "generating" until the call timed out, and from the notification's
 * goAsync Stop a long join risked a background ANR. The join is now bounded at 5 s; past that
 * Stop returns and the pending-tool repair runs once the job really ends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StopJoinTest {

    @Test
    fun `the stop join is bounded at 5 seconds`() {
        assertEquals(5_000L, STOP_JOIN_TIMEOUT_MS)
    }

    @Test
    fun `a job that ends in time is joined and repaired before stop returns`() = runTest {
        val job = launch { delay(60_000) }
        runCurrent()
        job.cancel()
        var repairs = 0
        val inline = joinThenRepair(listOf(job), STOP_JOIN_TIMEOUT_MS, backgroundScope) { repairs++ }
        assertTrue(inline)
        assertEquals(1, repairs)
        assertTrue("no wait for a job that ended at once: ${currentTime}ms", currentTime < STOP_JOIN_TIMEOUT_MS)
    }

    @Test
    fun `a job blocked past the bound lets stop return, and the repair waits for it`() = runTest {
        // A tool blocked in IO ignores cancellation until its call returns: modelled as 60 s of
        // work that cancellation cannot interrupt.
        val job = launch { withContext(NonCancellable) { delay(60_000) } }
        runCurrent()
        job.cancel()
        var repairs = 0
        val inline = joinThenRepair(listOf(job), STOP_JOIN_TIMEOUT_MS, backgroundScope) { repairs++ }
        assertFalse(inline)
        assertEquals("stop returned at the bound", STOP_JOIN_TIMEOUT_MS, currentTime)
        assertEquals("no repair while the job may still write its tools", 0, repairs)

        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals("the repair runs once the job ends", 1, repairs)
    }

    @Test
    fun `a caller cancelled mid-join still gets its repair`() = runTest {
        // stopGeneration runs on viewModelScope; leaving the chat right after Stop cancels it.
        val job = launch { withContext(NonCancellable) { delay(1_000) } }
        runCurrent()
        job.cancel()
        var repairs = 0
        val caller = launch { joinThenRepair(listOf(job), STOP_JOIN_TIMEOUT_MS, backgroundScope) { repairs++ } }
        advanceTimeBy(500)
        caller.cancel()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, repairs)
    }
}
