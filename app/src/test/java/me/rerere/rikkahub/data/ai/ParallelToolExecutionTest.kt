package me.rerere.rikkahub.data.ai

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - the concurrent tool batch primitive used for parallel-safe tool groups
 * ([launchToolBatch]): overlap, order preservation, per-tool failure isolation, and
 * cancellation propagation.
 */
class ParallelToolExecutionTest {

    /** Every body of the batch, awaited in order, as the loop's parallel path awaits them. */
    private suspend fun runBatch(
        bodies: List<suspend () -> List<UIMessagePart>>,
    ): List<Result<List<UIMessagePart>>> = coroutineScope { launchToolBatch(bodies).awaitAll() }

    @Test
    fun `bodies overlap`() = runBlocking {
        val started = CountDownLatch(2)
        val both = runBatch(
            listOf(
                {
                    started.countDown()
                    val met = started.await(3, TimeUnit.SECONDS)
                    listOf(UIMessagePart.Text("first met=$met"))
                },
                {
                    started.countDown()
                    val met = started.await(3, TimeUnit.SECONDS)
                    listOf(UIMessagePart.Text("second met=$met"))
                },
            )
        )
        val texts = both.map { it.getOrThrow().filterIsInstance<UIMessagePart.Text>().single().text }
        assertEquals(2, texts.size)
        assertTrue("first body must see both started (overlap)", texts[0].contains("met=true"))
        assertTrue("second body must see both started (overlap)", texts[1].contains("met=true"))
    }

    @Test
    fun `results keep input order`() = runBlocking {
        val results = runBatch(
            (1..4).map { index ->
                {
                    if (index == 2) Thread.sleep(30)
                    listOf(UIMessagePart.Text("out$index"))
                }
            }
        )
        val texts = results.map { it.getOrThrow().filterIsInstance<UIMessagePart.Text>().single().text }
        assertEquals(listOf("out1", "out2", "out3", "out4"), texts)
    }

    @Test
    fun `one failure does not sink its siblings`() = runBlocking {
        val results = runBatch(
            listOf(
                { throw IllegalStateException("boom") },
                { listOf(UIMessagePart.Text("ok")) },
            )
        )
        assertTrue("failing body captured", results[0].isFailure)
        assertTrue(results[1].isSuccess)
        assertEquals("boom", results[0].exceptionOrNull()?.message)
    }

    @Test
    fun `cancellation propagates instead of being captured`() = runBlocking {
        var caught = false
        try {
            runBatch(
                listOf(
                    { throw CancellationException("user stopped") },
                    { listOf(UIMessagePart.Text("never")) },
                )
            )
        } catch (expected: CancellationException) {
            caught = true
        }
        assertTrue("CancellationException must propagate", caught)
    }

    @Test
    fun `single body list still works`() = runBlocking {
        val results = runBatch(
            listOf({ listOf(UIMessagePart.Text("solo")) })
        )
        assertEquals(1, results.size)
        assertFalse(results[0].isFailure)
    }

    @Test
    fun `launchToolBatch completes deferreds independently`() = runBlocking {
        // dig 02 #3 - the incremental primitive: a slow sibling must not hold back the
        // completion of a fast one (the caller applies each as it arrives).
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val defers = kotlinx.coroutines.CoroutineScope(coroutineContext).launchToolBatch(
            listOf(
                { gate.await(); listOf(UIMessagePart.Text("slow")) },
                { listOf(UIMessagePart.Text("fast")) },
            )
        )
        val fast = kotlinx.coroutines.withTimeoutOrNull(3_000L) { defers[1].await() }
        assertTrue("fast deferred must finish while the slow one is gated", fast != null)
        assertTrue(fast!!.isSuccess)
        gate.complete(Unit)
        assertTrue(defers[0].await().isSuccess)
    }

    @Test
    fun `subagent waits get their own envelope floor`() {
        // dig 02 #2 - the turn clock must not chop a sub-agent wait the child's own
        // timeoutSeconds already bounds; a bigger remaining budget always wins.
        assertEquals(15L * 60_000, toolEnvelopeMs("subagent_dispatch", 1_000L))
        // deep-10 D6-24 - deep research advertises a 12-minute budget; the envelope must be
        // at least that or the turn cancels its own tool before the budget is spent.
        assertEquals(13L * 60_000, toolEnvelopeMs("deep_research", 1_000L))
        assertEquals(1_000L, toolEnvelopeMs("search_web", 1_000L))
        assertEquals(20 * 60_000L, toolEnvelopeMs("subagent_dispatch", 20L * 60_000L))
    }

    @Test
    fun `partition runs keeps consecutive safe runs and singleton unsafe runs`() {
        // dig 02 #12 - mixed batch shape: safe-run, unsafe, safe-run, unsafe, unsafe.
        val runs = partitionParallelRuns(listOf("s", "s", "u", "s", "u", "u")) { it == "s" }
        assertEquals(
            listOf(
                true to listOf("s", "s"),
                false to listOf("u"),
                true to listOf("s"),
                false to listOf("u"),
                false to listOf("u"),
            ),
            runs,
        )
        // All-safe stays one run; all-unsafe becomes singletons.
        assertEquals(listOf(true to listOf("s", "s")), partitionParallelRuns(listOf("s", "s")) { it == "s" })
        assertEquals(
            listOf(false to listOf("u"), false to listOf("u")),
            partitionParallelRuns(listOf("u", "u")) { it == "s" },
        )
    }
}
