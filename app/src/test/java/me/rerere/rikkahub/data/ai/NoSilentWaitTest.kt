package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** A stuck model is waited on visibly and briefly, and a turn's time limit holds mid-stream. */
class NoSilentWaitTest {

    private val stall = IOException("$STREAM_INACTIVITY_TIMEOUT_MESSAGE: no chunk within 120000ms (received 0)")

    @Test
    fun `a stalled stream is retried once, not five times`() {
        assertTrue(shouldRetryGenerationStreamFailure(stall, retryAttempt = 0, maxRetries = 5, receivedMeaningfulOutput = false))
        assertFalse(shouldRetryGenerationStreamFailure(stall, retryAttempt = 1, maxRetries = 5, receivedMeaningfulOutput = false))
        val reset = IOException("connection reset")
        assertTrue(shouldRetryGenerationStreamFailure(reset, retryAttempt = 1, maxRetries = 5, receivedMeaningfulOutput = false))
    }

    @Test
    fun `a thinking model gets longer for its first word`() {
        assertEquals(120_000L, firstChunkTimeoutFor(ReasoningLevel.OFF))
        assertEquals(180_000L, firstChunkTimeoutFor(ReasoningLevel.MEDIUM))
        // High and max efforts can think for minutes before the first word.
        assertEquals(300_000L, firstChunkTimeoutFor(ReasoningLevel.HIGH))
        assertEquals(600_000L, firstChunkTimeoutFor(ReasoningLevel.MAX))
    }

    @Test
    fun `the gap after the first chunk grows with the thinking level`() {
        assertEquals(60_000L, chunkGapTimeoutFor(ReasoningLevel.OFF))
        // A thinking model can go quiet between thought summaries for longer than a minute.
        assertEquals(90_000L, chunkGapTimeoutFor(ReasoningLevel.AUTO))
        assertEquals(90_000L, chunkGapTimeoutFor(ReasoningLevel.LOW))
        assertEquals(90_000L, chunkGapTimeoutFor(ReasoningLevel.MEDIUM))
        assertEquals(120_000L, chunkGapTimeoutFor(ReasoningLevel.HIGH))
        assertEquals(180_000L, chunkGapTimeoutFor(ReasoningLevel.XHIGH))
        assertEquals(180_000L, chunkGapTimeoutFor(ReasoningLevel.MAX))
    }

    @Test
    fun `the turn's time limit ends a stream that is still going`() = runBlocking {
        var now = 0L
        var deadlineHit = false
        val source = flow {
            emit("first words")
            now = 1_000L
            awaitCancellation()
        }
        val got = source.inactivityTimeout(
            firstChunkTimeoutMs = 60_000L,
            chunkTimeoutMs = 60_000L,
            deadlineElapsedMs = 1_050L,
            now = { now },
            onDeadline = { deadlineHit = true },
        ).toList()
        assertEquals(listOf("first words"), got)
        assertTrue(deadlineHit)
    }
}
