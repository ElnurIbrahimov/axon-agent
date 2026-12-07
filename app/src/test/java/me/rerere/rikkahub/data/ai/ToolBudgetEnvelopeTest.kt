package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.5.4 - the turn budget must be enforced BETWEEN tool-call batches, not
 * only between steps, and an in-flight tool envelope must be cancelled + marked when the
 * budget expires.
 *
 * The runtime behaviour predates this pin (it was verified in the P0.5 round); this test
 * freezes the three pieces so a refactor cannot silently drop them:
 *  1. [toolEnvelopeMs] floors (subagent/deep-research) vs the remaining turn clock;
 *  2. the pre-execution guard that skips a tool once the budget is exhausted;
 *  3. the mid-execution `withTimeoutOrNull(envelopeMs)` that really cancels the tool job.
 */
class ToolBudgetEnvelopeTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun source(): String =
        repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")

    @Test
    fun `ordinary tools get exactly the remaining turn budget`() {
        assertEquals(0L, toolEnvelopeMs("workspace_shell", 0L))
        assertEquals(5_000L, toolEnvelopeMs("workspace_shell", 5_000L))
        assertEquals(600_000L, toolEnvelopeMs("web_fetch", 600_000L))
        // Negative remaining stays negative so the caller's <=0 guard can skip the tool.
        assertTrue(toolEnvelopeMs("workspace_shell", -1L) <= 0L)
    }

    @Test
    fun `floored tools outlive an exhausted turn clock by design`() {
        // A sub-agent/deep-research run is bounded by its own timeout; the turn clock must
        // not chop it short. This is why the override floor exists.
        assertEquals(15L * 60_000, toolEnvelopeMs("subagent_dispatch", 1_000L))
        assertEquals(13L * 60_000, toolEnvelopeMs("deep_research", -5_000L))
        // A longer remaining budget still wins over the floor.
        assertEquals(1_200_000L, toolEnvelopeMs("deep_research", 1_200_000L))
    }

    @Test
    fun `music gets the minutes a long track takes`() {
        // X8: a music service answers only when the whole track is done (several minutes), so the
        // turn clock alone cut it off after it was paid for.
        assertEquals(7L * 60_000, toolEnvelopeMs("generate_music", 1_000L))
        assertEquals(7L * 60_000, toolEnvelopeMs("generate_music", -1L))
    }

    @Test
    fun `the budget is re-checked inside every batch and in-flight tools are cancelled`() {
        val src = source()
        // Between batches: remaining time is recomputed at execution time, not frozen at
        // enqueue time. Two sites: parallel batch body, sequential body (the queue no longer
        // carries a budget of its own).
        // audit-2026-10-23 3.1 - the recomputation now derives from the turn's ABSOLUTE
        // deadline (remainingTurnMs(deadlineMs, now)) instead of subtracting from a fixed
        // budget, so a retry cannot reset the clock. Same two sites.
        val recomputes = Regex(
            "val remainingMs = remainingTurnMs\\(deadlineMs, android\\.os\\.SystemClock\\.elapsedRealtime\\(\\)\\)",
        ).findAll(src).count()
        assertTrue("budget must be recomputed per batch/tool (found $recomputes)", recomputes >= 2)
        // Parallel batch body recomputes inside launchToolBatch.
        val parallelBody = src.substringAfter("batchScope.launchToolBatch(", "")
        assertTrue(
            "parallel batch must re-check the budget before executing",
            parallelBody.substringBefore("executeReadyTool(").contains("val remainingMs"),
        )
        // Pre-execution guard: an exhausted budget yields the cancellation marker, never a
        // silent execution.
        assertTrue(src.contains("if (envelopeMs <= 0L)"))
        assertTrue(src.contains("turn budget exceeded before tool started"))
        // Mid-execution: the tool coroutine is cancelled by the envelope and marked.
        assertTrue(src.contains("withTimeoutOrNull(envelopeMs) {"))
        assertTrue(src.contains("withContext(kotlinx.coroutines.Dispatchers.IO) { toolDef.execute(args) }"))
        assertTrue(src.contains("\"tool_cancelled_wall_clock\""))
        assertTrue(src.contains("tool execution exceeded its"))
        // Both outcomes are traced distinctly (skipped_budget vs timeout).
        assertTrue(src.contains("outcomeKind = \"skipped_budget\""))
        assertTrue(src.contains("outcomeKind = \"timeout\""))
    }
}
