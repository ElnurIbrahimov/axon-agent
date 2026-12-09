package me.rerere.locallm.litert

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The LiteRT-LM SDK says nothing while an engine initialises or reads the prompt, and the app's
 * stall watchdog ends a stream that stays quiet: a slow but healthy first turn was cut with no
 * heartbeat to show for it. The stream now vouches for that silent work, up to a cap so a hung
 * engine still meets the watchdog, and every message the engine delivers counts as life.
 *
 * Runs on virtual time: an engine init of minutes takes no real time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineLivenessTest {

    private val time = VirtualTime()

    /** The test scheduler's clock: runs tasks in due-time order, then in the order they arrived. */
    private class VirtualTime {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)

        val nowMs: Long
            get() = scheduler.currentTime

        /** Runs everything due up to [ms], that moment included, and leaves the clock at [ms]. */
        fun advanceTo(ms: Long) {
            scheduler.advanceTimeBy(ms - scheduler.currentTime)
            scheduler.runCurrent()
        }
    }

    /** What one collection of an [engineStream] received, and when (virtual ms). */
    private class Recording {
        val chunks = mutableListOf<Pair<Long, StreamChunk>>()
        var failure: Throwable? = null
        lateinit var job: Job

        val heartbeats: List<Long>
            get() = chunks.filter { it.second == StreamChunk.Heartbeat }.map { it.first }
    }

    /** Collects a stream whose engine does [work]: a heartbeat tick every 15 s, vouching every 5 s. */
    private fun record(work: suspend ProducerScope<StreamChunk>.(EngineLiveness) -> Unit): Recording {
        val recording = Recording()
        // Every touch is a new instant, whatever the virtual clock says.
        var touches = 0L
        val scope = CoroutineScope(time.dispatcher + CoroutineExceptionHandler { _, e -> recording.failure = e })
        recording.job = scope.launch {
            engineStream(tickMs = 15_000L, pulseMs = 5_000L, clock = { ++touches }, body = work)
                .collect { recording.chunks += time.nowMs to it }
        }
        return recording
    }

    /** Stops a stream that is still waiting on its engine. */
    private fun Recording.cancel() {
        job.cancel()
        time.advanceTo(time.nowMs)
        assertNull(failure)
    }

    @Test
    fun `a slow engine init is vouched for with a heartbeat every tick`() {
        val run = record { engine ->
            engine.silentWork(capMs = 300_000L)
            delay(125_000L) // the engine loads and reads the prompt without a word
            engine.onMessage()
            send(StreamChunk.TextDelta("text", "hello"))
        }
        time.advanceTo(600_000L)

        assertNull(run.failure)
        assertEquals((1..8).map { it * 15_000L }, run.heartbeats)
        assertEquals(125_000L to StreamChunk.TextDelta("text", "hello"), run.chunks.last())
        assertTrue("the stream ended with the reply", run.job.isCompleted)
    }

    @Test
    fun `a hung engine is vouched for only up to the cap`() {
        val run = record { engine ->
            engine.silentWork(capMs = 60_000L)
            awaitCancellation() // no message, ever
        }
        time.advanceTo(600_000L)

        // The vouching stops at the cap, the tick at the cap reports its last touches, and from
        // then on the watchdog sees the silence.
        assertEquals(listOf(15_000L, 30_000L, 45_000L, 60_000L), run.heartbeats)
        run.cancel()
    }

    @Test
    fun `an idle stream sends no heartbeats`() {
        val run = record { awaitCancellation() }
        time.advanceTo(600_000L)

        assertEquals(emptyList<Long>(), run.heartbeats)
        run.cancel()
    }

    @Test
    fun `once the engine speaks, its silence is no longer vouched for`() {
        val run = record { engine ->
            engine.silentWork(capMs = 300_000L)
            delay(20_000L)
            engine.onMessage()
            send(StreamChunk.TextDelta("text", "hel"))
            awaitCancellation() // the engine hangs mid-reply
        }
        time.advanceTo(600_000L)

        // The tick after the first message reports it. The rest of the cap is not spent on a
        // hang after it: the watchdog's gap between chunks applies from there.
        assertEquals(listOf(15_000L, 30_000L), run.heartbeats)
        assertEquals(1, run.chunks.count { it.second is StreamChunk.TextDelta })
        run.cancel()
    }

    @Test
    fun `every message counts as life, the ones that carry no text included`() {
        val run = record { engine ->
            engine.silentWork(capMs = 30_000L)
            delay(10_000L)
            repeat(30) { // two minutes of messages with nothing to show, as while it thinks
                engine.onMessage()
                delay(4_000L)
            }
            awaitCancellation()
        }
        time.advanceTo(600_000L)

        // Well past the 30 s cap, the messages alone keep a heartbeat in every tick until they
        // stop (the last one at 126 s).
        assertEquals((1..9).map { it * 15_000L }, run.heartbeats)
        run.cancel()
    }
}

/**
 * How long a stream vouches for an engine that has not spoken yet. It comes from the model's
 * last measured prompt speed, so a fast engine that hangs is caught early and a slow one is
 * given its time; a model never measured gets a generous default.
 */
class SilentWorkCapTest {

    @Test
    fun `a model never measured gets five minutes`() {
        assertEquals(300_000L, LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = null))
    }

    @Test
    fun `a measured model gets the init allowance plus twice the predicted prompt read`() {
        // 8000 chars is about 2000 tokens; at 100 tokens/s the read takes 20 s.
        assertEquals(
            120_000L + 2 * 20_000L,
            LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = 100.0),
        )
    }

    @Test
    fun `a slower measurement is given longer, up to a ceiling`() {
        val fast = LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = 100.0)
        val slow = LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = 10.0)
        assertTrue("slow=$slow fast=$fast", slow > fast)
        assertEquals(900_000L, LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = 0.001))
    }

    @Test
    fun `a sample with no usable speed counts as no measurement`() {
        listOf(0.0, -3.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { tps ->
            assertEquals("tps=$tps", 300_000L, LiteRtProvider.silentWorkCapMs(promptChars = 8_000, prefillTokensPerSecond = tps))
        }
    }
}
