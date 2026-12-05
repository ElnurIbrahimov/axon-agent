package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keep-alive pings prove the server is alive between chunks, but a server that only pings
 * never produced anything, so they do not stretch the first-chunk allowance.
 */
class StallWatchdogHeartbeatTest {

    @Test
    fun `pings keep a slow stream alive between chunks and are not passed on`() = runTest {
        val source = flow {
            emit("text")
            repeat(5) {
                delay(40_000)
                emit("ping")
            }
            emit("more")
        }
        val out = source.inactivityTimeout(
            firstChunkTimeoutMs = 120_000,
            chunkTimeoutMs = 60_000,
            now = { testScheduler.currentTime },
            isHeartbeat = { it == "ping" },
        ).toList()
        assertEquals(listOf("text", "more"), out)
    }

    @Test
    fun `a model that keeps saying it is working may think past the first-chunk allowance`() = runTest {
        // Silent reasoning (gpt-5 high, pro models): lifecycle events arrive, no text yet. The
        // watchdog used to kill it at the first-chunk allowance and re-bill the reasoning.
        val source = flow {
            repeat(10) {
                delay(30_000)
                emit("ping")
            }
            emit("answer")
        }
        val out = source.inactivityTimeout(
            firstChunkTimeoutMs = 120_000,
            chunkTimeoutMs = 60_000,
            now = { testScheduler.currentTime },
            isHeartbeat = { it == "ping" },
        ).toList()
        assertEquals(listOf("answer"), out)
    }

    @Test
    fun `pings alone still end at the stretched first-chunk ceiling`() = runTest {
        val source = flow {
            repeat(20) {
                delay(30_000)
                emit("ping")
            }
            emit("late")
        }
        val failure = try {
            source.inactivityTimeout(
                firstChunkTimeoutMs = 120_000,
                chunkTimeoutMs = 60_000,
                now = { testScheduler.currentTime },
                isHeartbeat = { it == "ping" },
            ).toList()
            null
        } catch (e: java.io.IOException) {
            e
        }
        assertTrue("timed out: $failure", failure is java.io.IOException)
        assertTrue(
            "at the ceiling (4x the first-chunk allowance), not forever: ${testScheduler.currentTime}",
            testScheduler.currentTime <= 481_000,
        )
    }

    @Test
    fun `the hard cap counts usage outside the sent window`() {
        val window = listOf(
            me.rerere.ai.ui.UIMessage(
                role = me.rerere.ai.core.MessageRole.ASSISTANT,
                parts = emptyList(),
                usage = TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 150),
            ),
        )
        val totals = TokenBudgetTracker.aggregate(window, baselineTotalTokens = 10_000)
        assertEquals(10_150L, totals.totalTokens)
        assertEquals(
            TokenBudgetTracker.BudgetStatus.OVER_HARD,
            TokenBudgetTracker.classify(totals, softCap = null, hardCap = 10_000),
        )
    }
}
