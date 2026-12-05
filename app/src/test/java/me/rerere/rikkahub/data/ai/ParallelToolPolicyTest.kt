package me.rerere.rikkahub.data.ai

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.8 - parallel tool batches are bounded and consent comes from policy
 * metadata, not the tool definition's own flag.
 */
class ParallelToolPolicyTest {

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
    fun `only pure-read policy classes may overlap`() {
        // Pure reads: device/file reads and remote reads.
        assertTrue(ToolApprovalDefaults.isParallelSafeByPolicy("search_web"))
        assertTrue(ToolApprovalDefaults.isParallelSafeByPolicy("find_node"))
        assertTrue(ToolApprovalDefaults.isParallelSafeByPolicy("telegram_get_commands"))
        assertTrue(ToolApprovalDefaults.isParallelSafeByPolicy("keystore_list_keys"))

        // Mutations, remote sends, spend and privileged tools serialize even when their tool
        // definition declares parallelSafe = true.
        assertFalse(ToolApprovalDefaults.isParallelSafeByPolicy("telegram_send_message"))
        assertFalse(ToolApprovalDefaults.isParallelSafeByPolicy("schedule_job"))
        assertFalse(ToolApprovalDefaults.isParallelSafeByPolicy("send_sms"))
        assertFalse(ToolApprovalDefaults.isParallelSafeByPolicy("keystore_decrypt"))
        assertFalse("unclassified tools fail closed", ToolApprovalDefaults.isParallelSafeByPolicy("brand_new_tool"))
        assertFalse("MCP-relayed tools are never parallel", ToolApprovalDefaults.isParallelSafeByPolicy("mcp__fs__write"))
    }

    @Test
    fun `tools whose class understates their writes never overlap`() {
        // audit-2026-10-25 0.6 - clipboard_tool is classified READ_ONLY but has a set branch, and
        // download_file is REMOTE_READ but writes a file. Their class alone said "side-effect free".
        assertFalse(
            "clipboard_tool writes the system clipboard",
            ToolApprovalDefaults.isParallelSafeByPolicy("clipboard_tool"),
        )
        assertFalse(
            "download_file writes to disk",
            ToolApprovalDefaults.isParallelSafeByPolicy("download_file"),
        )
    }

    @Test
    fun `a UI-mediated writer is not an unattended keep`() {
        // audit-2026-10-25 0.5 - ACTION_INSERT hands the user a composer to tap; headless there is
        // no tap, so claiming success unattended was structurally false.
        assertFalse(
            "create_calendar_event needs a human tap on the composer",
            ToolApprovalDefaults.allowedUnattended("create_calendar_event"),
        )
        assertFalse(
            "create_contact needs a human tap on the composer",
            ToolApprovalDefaults.allowedUnattended("create_contact"),
        )
        // The read-only sibling stays available to scheduled briefs.
        assertTrue(ToolApprovalDefaults.allowedUnattended("calendar_query"))
    }

    @Test
    fun `the generation loop consults policy metadata before running tools concurrently`() {
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        val partition = loop.substringAfter("partitionParallelRuns(readyExecutions)")
            .substringBefore("if (concurrent && run.size > 1)")
        assertTrue("definition flag is still required", partition.contains("exec.toolDef.parallelSafe"))
        assertTrue("policy consent is required", partition.contains("isParallelSafeByPolicy(exec.toolDef.name)"))
    }

    @Test
    fun `a batch never overlaps more than the cap`() = runBlocking {
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val total = AtomicInteger(0)
        val scope = kotlinx.coroutines.CoroutineScope(coroutineContext)
        val deferred = scope.launchToolBatch(
            (1..12).map {
                {
                    val now = inFlight.incrementAndGet()
                    peak.updateAndGet { previous -> maxOf(previous, now) }
                    try {
                        Thread.sleep(20)
                        total.incrementAndGet()
                        listOf(UIMessagePart.Text("ok"))
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            },
        )
        deferred.forEach { it.await().getOrThrow() }
        assertTrue("all bodies ran", total.get() == 12)
        assertTrue("overlap capped at the declared limit, peak=${peak.get()}", peak.get() <= MAX_PARALLEL_TOOL_CONCURRENCY)
        assertEquals("cap is 4", 4, MAX_PARALLEL_TOOL_CONCURRENCY)
    }
}
