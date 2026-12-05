package me.rerere.rikkahub.data.ai

import java.io.File
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - pins the parallelSafe flag set and its invariants: only pure,
 * non-approval reads are flagged; approval-gated tools must never be flagged; the loop
 * batches only when EVERY member of the ready set is flagged.
 */
class ParallelToolFlagsTest {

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

    @Test
    fun `exactly the search tools are flagged parallelSafe`() {
        val searchTools = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/SearchTools.kt").readText().replace("\r\n", "\n")
        assertEquals(
            "search_web only - scrape_web became approval-gated in deep-10 03-F2",
            1,
            Regex("parallelSafe = true").findAll(searchTools).count(),
        )
        assertTrue(searchTools.contains("name = \"search_web\",\n                parallelSafe = true"))
        assertFalse(
            "approval-gated scrape_web must not carry the parallel-safe flag",
            searchTools.contains("name = \"scrape_web\",\n                    parallelSafe"),
        )
    }

    @Test
    fun `approval-gated web fetch tools are never flagged`() {
        val fetch = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/WebFetchTool.kt").readText().replace("\r\n", "\n")
        val extract = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/WebExtractTool.kt").readText().replace("\r\n", "\n")
        assertFalse("web_fetch must stay sequential (approval-gated)", fetch.contains("parallelSafe"))
        assertFalse("web_extract must stay sequential (approval-gated)", extract.contains("parallelSafe"))
        assertTrue(ToolApprovalDefaults.requiresApproval("web_fetch"))
        assertTrue(ToolApprovalDefaults.requiresApproval("web_extract"))
    }

    @Test
    fun `flagged tools carry no approval gate`() {
        assertFalse(ToolApprovalDefaults.requiresApproval("search_web"))
        // deep-10 03-F2 - scrape_web is approval-gated now (its un-gated egress was closed),
        // and an approval-gated tool must not be flagged parallelSafe.
        assertTrue(ToolApprovalDefaults.requiresApproval("scrape_web"))
    }

    @Test
    fun `the loop partitions ready sets into parallel-safe runs and restores order`() {
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        // dig 02 #12 - consecutive parallelSafe runs (not only all-safe sets) batch.
        // Audit 2026-10-18 P1.3.8 - the definition flag is combined with policy metadata, so
        // a side-effecting tool that declares parallelSafe never overlaps another mutation.
        assertTrue("run partition", loop.contains("partitionParallelRuns(readyExecutions)"))
        assertTrue("definition flag still required", loop.contains("exec.toolDef.parallelSafe"))
        assertTrue("policy consent required", loop.contains(".isParallelSafeByPolicy(exec.toolDef.name)"))
        assertTrue("run gate", loop.contains("if (concurrent && run.size > 1) {"))
        assertTrue("uses the incremental batch primitive", loop.contains("launchToolBatch("))
        assertTrue("order restored", loop.contains("executedTools += toolsToProcess.mapNotNull { part -> executedById[part.toolCallId] }"))
        assertTrue("shared executor", loop.contains("executeReadyTool("))
        assertTrue("cancellation rethrow present in the sequential path", loop.contains("if (failure is CancellationException) throw failure"))
    }
}
