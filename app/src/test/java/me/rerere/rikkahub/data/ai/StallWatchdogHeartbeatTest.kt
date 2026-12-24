package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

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
    fun `a stream closed with a failure ends with that failure, after what arrived`() = runBlocking {
        // As the provider clients build theirs (sseChunkFlow): okhttp's callback closes the channel.
        val source = callbackFlow {
            trySend("ten eleven")
            close(IOException("connection reset"))
            awaitClose {}
        }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
        val got = mutableListOf<String>()
        val failure = runCatching {
            source.inactivityTimeout(firstChunkTimeoutMs = 60_000, chunkTimeoutMs = 60_000, now = { 0L }).collect { got += it }
        }.exceptionOrNull()
        assertEquals(listOf("ten eleven"), got)
        assertTrue("$failure", failure is IOException && failure.message == "connection reset")
    }

    @Test
    fun `a stream closed without a failure is simply over`() = runBlocking {
        val source = callbackFlow {
            trySend("done")
            close()
            awaitClose {}
        }.buffer(Channel.UNLIMITED).flowOn(Dispatchers.IO)
        assertEquals(
            listOf("done"),
            source.inactivityTimeout(firstChunkTimeoutMs = 60_000, chunkTimeoutMs = 60_000, now = { 0L }).toList(),
        )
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
    fun `a phone model reading a long chat is not cut by the heartbeat ceiling`() = runTest {
        // A cold read of a long chat on a slow phone: one prompt slice every 55 s for 15 minutes,
        // each reported as a heartbeat, then the first word.
        val source = flow {
            repeat(16) {
                delay(55_000)
                emit("slice")
            }
            emit("answer")
        }
        val level = me.rerere.ai.core.ReasoningLevel.OFF
        val out = source.inactivityTimeout(
            firstChunkTimeoutMs = firstChunkTimeoutFor(level),
            chunkTimeoutMs = chunkGapTimeoutFor(level, onDevice = true),
            now = { testScheduler.currentTime },
            isHeartbeat = { it == "slice" },
            heartbeatCeilingMs = heartbeatCeilingFor(level, onDevice = true),
        ).toList()
        assertEquals(listOf("answer"), out)
        assertTrue("past the cloud ceiling: ${testScheduler.currentTime}", testScheduler.currentTime > 480_000)
    }

    @Test
    fun `a phone model gets a gap a slow prompt slice fits in, a cloud host does not`() = runTest {
        fun slowSlices() = flow {
            emit("text")
            repeat(3) {
                delay(150_000)
                emit("slice")
            }
            emit("more")
        }
        val level = me.rerere.ai.core.ReasoningLevel.OFF
        val onPhone = slowSlices().inactivityTimeout(
            firstChunkTimeoutMs = firstChunkTimeoutFor(level),
            chunkTimeoutMs = chunkGapTimeoutFor(level, onDevice = true),
            now = { testScheduler.currentTime },
            isHeartbeat = { it == "slice" },
        ).toList()
        assertEquals(listOf("text", "more"), onPhone)

        val cloud = try {
            slowSlices().inactivityTimeout(
                firstChunkTimeoutMs = firstChunkTimeoutFor(level),
                chunkTimeoutMs = chunkGapTimeoutFor(level, onDevice = false),
                now = { testScheduler.currentTime },
                isHeartbeat = { it == "slice" },
            ).toList()
            null
        } catch (e: java.io.IOException) {
            e
        }
        assertTrue("the cloud gap still ends it: $cloud", cloud is java.io.IOException)
    }

    @Test
    fun `only phone models lose the ceiling and get the longer gap`() {
        val off = me.rerere.ai.core.ReasoningLevel.OFF
        val high = me.rerere.ai.core.ReasoningLevel.HIGH
        assertEquals(null, heartbeatCeilingFor(off, onDevice = true))
        assertEquals(480_000L, heartbeatCeilingFor(off, onDevice = false))
        assertEquals(ON_DEVICE_CHUNK_GAP_MS, chunkGapTimeoutFor(off, onDevice = true))
        assertEquals(chunkGapTimeoutFor(off), chunkGapTimeoutFor(off, onDevice = false))
        assertEquals("a longer level gap is kept", 180_000L, chunkGapTimeoutFor(me.rerere.ai.core.ReasoningLevel.MAX, onDevice = true))
        assertEquals(chunkGapTimeoutFor(high), chunkGapTimeoutFor(high, onDevice = false))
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
