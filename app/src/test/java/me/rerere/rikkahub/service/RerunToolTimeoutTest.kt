package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ten-lens 05-P2 - per-tool re-run timeouts (the flat 60 s cap starved deep_research). */
class RerunToolTimeoutTest {

    @Test
    fun `deep_research re-runs get the engine budget plus a synthesis margin`() {
        // deep-20 C36 - track the TOOL-level engine budget (DEEP_BUDGET_MS, 12 min) the
        // C25 fix wired the re-run cap to; the old expectation kept the stale 8-min
        // constant whose +margin cap (10 min) killed deep runs mid-synthesis.
        val expected = me.rerere.rikkahub.data.ai.tools.DEEP_BUDGET_MS + 120_000L
        assertEquals(expected, rerunTimeoutMsFor("deep_research"))
    }

    @Test
    fun `other tools keep the default cap`() {
        assertEquals(RERUN_DEFAULT_TIMEOUT_MS, rerunTimeoutMsFor("web_search"))
        assertEquals(RERUN_DEFAULT_TIMEOUT_MS, rerunTimeoutMsFor("read_file"))
    }

    @Test
    fun `rerunTool uses the per-tool timeout`() {
        // I8.4 - the rerun body moved to ChatApprovalController.
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("rerunTimeoutMsFor(toolPart.toolName)"))
        assertFalse(
            "the flat 60 s cap must not return",
            src.contains("withTimeoutOrNull(60_000L) { tool.execute("),
        )
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }
}
