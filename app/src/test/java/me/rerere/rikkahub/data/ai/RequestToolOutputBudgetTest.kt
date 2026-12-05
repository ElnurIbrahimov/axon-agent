package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * audit-2026-10-23 3.2b - the per-call cap bounded ONE tool call. Four tools in one step each got
 * their own 32 KiB, so a single request could still carry ~128 KiB - the "cap" bounded a unit the
 * model never sees. `ToolOutputBudget` tracks what the step already spent and hands each call the
 * smaller of the per-call cap and what is left.
 */
class RequestToolOutputBudgetTest {

    @Test
    fun `the first call may use the whole per-call cap`() {
        val budget = ToolOutputBudget()
        assertEquals(MAX_TOOL_OUTPUT_BYTES, budget.claim())
    }

    @Test
    fun `a step cannot exceed the request total`() {
        val budget = ToolOutputBudget()
        var spent = 0
        // Keep claiming the per-call cap; the request budget must stop the total at the ceiling.
        repeat(10) {
            val granted = budget.claim()
            spent += granted
            assertTrue(
                "the step spent $spent bytes, over the ${MAX_REQUEST_TOOL_OUTPUT_BYTES} ceiling",
                spent <= MAX_REQUEST_TOOL_OUTPUT_BYTES + MIN_TOOL_OUTPUT_BYTES * 10,
            )
        }
        assertTrue("three full calls fit in the request budget", spent >= MAX_REQUEST_TOOL_OUTPUT_BYTES)
    }

    @Test
    fun `an exhausted budget still grants the minimum envelope`() {
        val budget = ToolOutputBudget(remainingBytes = 0)
        // Never zero: the truncated tool must still carry its "this was cut" marker.
        assertEquals(MIN_TOOL_OUTPUT_BYTES, budget.claim())
    }

    @Test
    fun `a partial remainder is granted rather than nothing`() {
        val budget = ToolOutputBudget(remainingBytes = 1_000)
        assertEquals(1_000, budget.claim())
        assertEquals(0, budget.remainingBytes)
    }

    @Test
    fun `claiming never goes negative`() {
        val budget = ToolOutputBudget(remainingBytes = 100)
        budget.claim()
        assertEquals(0, budget.remainingBytes)
        assertEquals(MIN_TOOL_OUTPUT_BYTES, budget.claim())
    }

    @Test
    fun `small results are charged their real size and leave room for a large one`() {
        val budget = ToolOutputBudget()
        repeat(3) { assertEquals(MAX_TOOL_OUTPUT_BYTES, budget.claim(actualBytes = 100)) }

        assertEquals(MAX_REQUEST_TOOL_OUTPUT_BYTES - 300, budget.remainingBytes)
        assertEquals(MAX_TOOL_OUTPUT_BYTES, budget.claim(actualBytes = 50_000))
    }

    @Test
    fun `an oversized result is charged only the allowance it is cut to`() {
        val budget = ToolOutputBudget()
        assertEquals(MAX_TOOL_OUTPUT_BYTES, budget.claim(actualBytes = 1_000_000))
        assertEquals(MAX_REQUEST_TOOL_OUTPUT_BYTES - MAX_TOOL_OUTPUT_BYTES, budget.remainingBytes)
    }

    @Test
    fun `concurrent claims are each charged exactly once`() {
        val budget = ToolOutputBudget()
        val threads = 8
        val claimsPerThread = 1_000
        runConcurrently(threads) { repeat(claimsPerThread) { budget.claim(actualBytes = 7) } }

        // 56,000 bytes fit in the budget, so every charge must have landed: a lost update
        // would leave more than this behind.
        assertEquals(MAX_REQUEST_TOOL_OUTPUT_BYTES - threads * claimsPerThread * 7, budget.remainingBytes)
    }

    @Test
    fun `concurrent large claims never hand out more than the request total`() {
        val budget = ToolOutputBudget()
        val grants = Collections.synchronizedList(mutableListOf<Int>())
        runConcurrently(8) { repeat(50) { grants += budget.claim(actualBytes = MAX_TOOL_OUTPUT_BYTES) } }

        assertEquals(0, budget.remainingBytes)
        assertEquals(3, grants.count { it == MAX_TOOL_OUTPUT_BYTES })
        assertTrue(grants.filter { it > MIN_TOOL_OUTPUT_BYTES }.sum() <= MAX_REQUEST_TOOL_OUTPUT_BYTES)
        assertTrue(grants.all { it >= MIN_TOOL_OUTPUT_BYTES })
    }

    private fun runConcurrently(threads: Int, work: () -> Unit) {
        val start = CountDownLatch(1)
        val workers = List(threads) {
            thread {
                start.await()
                work()
            }
        }
        start.countDown()
        workers.forEach { it.join() }
    }
}
