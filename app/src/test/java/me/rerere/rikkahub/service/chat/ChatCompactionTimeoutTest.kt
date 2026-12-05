package me.rerere.rikkahub.service.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Deep-10 C04 - the compaction timeouts must surface as [CompactionTimeoutException], a
 * normal failure the turn's error path can render. They previously escaped as
 * TimeoutCancellationException (a CancellationException), which ChatService rethrows -
 * killing the turn with no error card, no stop marker and a paused queue.
 */
class ChatCompactionTimeoutTest {

    @Test
    fun `timeout is converted to a typed non-cancellation failure`() = runBlocking {
        try {
            withCompactionTimeout(40, "unit") { delay(2_000) }
            fail("expected CompactionTimeoutException")
        } catch (e: CompactionTimeoutException) {
            assertTrue(e.message!!.contains("compaction unit timed out"))
        }
    }

    @Test
    fun `a compaction timeout is not a cancellation at the type level`() {
        assertFalse(
            "the turn failure path must not mistake it for user cancellation",
            CancellationException::class.java.isAssignableFrom(CompactionTimeoutException::class.java),
        )
    }

    @Test
    fun `fast block returns its value`() = runBlocking {
        val v = withCompactionTimeout(2_000, "unit") { 42 }
        assertTrue(v == 42)
    }

    @Test
    fun `genuine upstream cancellation still propagates as cancellation`() = runBlocking {
        var captured: Throwable? = null
        val job = launch {
            try {
                withCompactionTimeout(60_000, "unit") { delay(60_000) }
            } catch (t: Throwable) {
                captured = t
            }
        }
        yield()
        job.cancelAndJoin()
        val t = captured
        assertTrue("expected a cancellation, got $t", t is CancellationException)
        assertFalse(
            "must not be misclassified as a compaction timeout",
            t is CompactionTimeoutException,
        )
    }
}
