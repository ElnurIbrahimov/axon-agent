package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 2026-10-11 pins for two GenerationLoop edges that are not reachable from the
 * message-level unit harnesses:
 *
 *  - L1-02: the concurrent tool-batch path must recompute the per-tool turn budget at
 *    execution time; the queued `remainingMs` froze during pre-checks, before the batch
 *    window (the sequential path already recomputes).
 *  - L1D-07: a stream retry must rewind the failed attempt's partial emission. A
 *    ToolCallStart is not "meaningful", so a transport failure after it used to retry with
 *    the name-only ghost part still in `emittedMessages`; the ghost then executed with `{}`.
 */
class GenerationLoopResilienceGuardTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun loopSource(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")

    @Test
    fun `concurrent tool batch recomputes the turn budget at execution time`() {
        val src = loopSource()
        // dig 02 #12 - the concurrent path now runs per consecutive parallelSafe RUN.
        val concurrentBlock = src
            .substringAfter("if (concurrent && run.size > 1) {")
            .substringBefore("} else {")
        assertTrue(
            "the concurrent batch must recompute remainingMs at execution time (ten-lens-2026-10-11 L1-02)",
            // audit-2026-10-23 3.1 - recomputed from the turn's ABSOLUTE deadline now: the old
            // form subtracted from a fixed budget anchored to a per-call clock, which is exactly
            // what let a retry restart the turn budget.
            concurrentBlock.contains(
                "val remainingMs = remainingTurnMs(deadlineMs, android.os.SystemClock.elapsedRealtime())",
            ),
        )
        assertFalse(
            "the concurrent batch must not reuse the queue-time frozen budget",
            concurrentBlock.contains("exec.remainingMs"),
        )
    }

    @Test
    fun `stream retry rewinds the failed attempt's partial emission`() {
        val src = loopSource()
        assertTrue(
            "the handler must be reassignable so a retry can restart it from scratch",
            src.contains("var streamChunkHandler = StreamChunkHandler(model, continueLastText = continueReply"),
        )
        val retryBlock = src
            .substringAfter("if (shouldRetry) {")
            .substringBefore("delay(delayMs)")
        assertTrue(
            "a retry must rewind emittedMessages to the pre-stream input (ten-lens-2026-10-11 L1D-07)",
            // stepStartMessages is the pre-stream input with the reply's previous step usage cleared.
            retryBlock.contains("emittedMessages = stepStartMessages"),
        )
        assertTrue(
            "a retry must restart the stream chunk handler",
            retryBlock.contains("streamChunkHandler = StreamChunkHandler(model, continueLastText = continueReply"),
        )
    }

    @Test
    fun `the turn budget clock starts after the planning pass`() {
        val src = loopSource()
        // The turn's clock is a property of its TurnRun, set in runTurn once the planning call returns.
        val clock = src.indexOf("turnStartMs = android.os.SystemClock.elapsedRealtime()")
        val planCall = src.indexOf("plannedSteps = planTurn(")
        assertTrue("planning pass call must be present", planCall > 0)
        assertTrue(
            "the turn budget clock must start after the planning call (ten-lens-2026-10-11 L1-05)",
            clock > planCall,
        )
    }
}
