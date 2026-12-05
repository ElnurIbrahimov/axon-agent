package me.rerere.rikkahub.research

import java.io.File
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M47 - unattended research digests: tool, preset, starter, approval posture. */
class ResearchDigestsTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the digest tool is a snippet-only sibling and stays unattended-legal`() {
        val tool = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ResearchTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("fun researchDigestTool("))
        assertTrue(tool.contains("name = \"research_digest\""))
        assertTrue(tool.contains("fetchEnabled = false"))

        val ctrl = (repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText() + repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAssembly.kt").readText()).replace("\r\n", "\n")
        assertTrue(ctrl.contains("researchDigestToolFor("))
        assertTrue(ctrl.contains("add(researchDigestToolFor(settings, invocationCtx))"))

        val meta = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolPolicyMetadata.kt").readText().replace("\r\n", "\n")
        assertTrue(meta.contains("\"research_digest\" to ToolPolicyClass.SPEND"))

        // The whole point: the digest is NOT in the unattended-forbidden class (unlike its
        // full sibling deep_research).
        assertTrue(ToolApprovalDefaults.allowedUnattended("research_digest"))
        assertFalse("research_digest" in ToolApprovalDefaults.UNATTENDED_FORBIDDEN)
        // A sealed run (one that read his notifications, SMS or mail) still refuses it.
        assertFalse(ToolApprovalDefaults.allowedInSealedRun("research_digest"))
    }

    @Test
    fun `the preset and the starter are wired`() {
        val job = repoFile("app/src/main/java/me/rerere/rikkahub/data/brief/ResearchDigestJob.kt").readText().replace("\r\n", "\n")
        assertTrue(job.contains("JOB_ID = \"research-digest\""))
        assertTrue(job.contains("research_digest with question="))
        assertTrue(job.contains("catchup = \"skip\""))

        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun createResearchDigest("))

        val screen = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(screen.contains("ResearchDigestStarterRow"))
        assertTrue(screen.contains("scheduled_jobs_digest_card_title"))
        assertTrue(screen.contains("vm.createResearchDigest("))
    }
}
