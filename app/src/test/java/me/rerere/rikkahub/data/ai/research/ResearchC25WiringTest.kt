package me.rerere.rikkahub.data.ai.research

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C25 part-1 - research wiring pins: the progress bus has ONE source of truth, the
 * digest's citations resolve against its own tool, its rerun timeout is budget-aware, the
 * history row write is guarded, and creating a digest ensures the web-search gate is on.
 */
class ResearchC25WiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `progress bus has a single source of truth`() {
        val bus = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/research/ResearchProgressBus.kt").readText().replace("\r\n", "\n")
        // code form only: the file's explaining comment legitimately mentions the field.
        assertFalse("dead lastAny declaration", bus.contains("private val lastAny"))
        assertFalse("dead lastAny writes", bus.contains("lastAny["))
    }

    @Test
    fun `digest citations resolve and its rerun timeout is budget-aware`() {
        val cit = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/message/CitationResolution.kt").readText().replace("\r\n", "\n")
        assertTrue(cit.contains("\"research_digest\" -> \"sources\""))
        val sup = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatSupportFunctions.kt").readText().replace("\r\n", "\n")
        assertTrue(sup.contains("\"research_digest\" to"))
        assertTrue("deep entry uses the real ceiling", sup.contains("DEEP_BUDGET_MS + 120_000L"))
    }

    @Test
    fun `research row write is guarded and digest creation enables web search`() {
        val tool = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ResearchTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("research run row write failed"))
        val vm = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsViewModel.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(vm.contains("if (!assistant.enableWebSearch)"))
    }

    @Test
    fun `a system pause is booked as cancelled, not as a failed Agent activity`() {
        // Each pause marked the run's Agent activity entry failed, and its resume opened a new one.
        val tool = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ResearchTool.kt")
        val catch = tool.substringAfter("internal suspend fun runPersistedResearch(").substringAfter("} catch (t: Throwable) {")
            .substringBefore("} finally {")
        assertTrue(me.rerere.rikkahub.testsupport.SourcePin.contains(catch, "val paused = t is CancellationException && pausedOnCancel()"))
        assertTrue(
            me.rerere.rikkahub.testsupport.SourcePin.contains(
                catch,
                "runRepository.markTerminal(ledgerId, if (paused) AgentRunStatus.cancelled else AgentRunStatus.failed, if (paused) \"paused, resumes\" else reason)",
            ),
        )
        val worker = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ResearchWorker.kt")
        assertTrue(
            me.rerere.rikkahub.testsupport.SourcePin.contains(
                worker,
                "pausedOnCancel = { Build.VERSION.SDK_INT >= 31 && researchStopOutcome(stopReason) == ResearchStopOutcome.Paused },",
            ),
        )
    }

    private val workerCode by lazy {
        me.rerere.rikkahub.testsupport.SourcePin.stripComments(
            me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ResearchWorker.kt"),
        )
    }

    @Test
    fun `a crash retry waits as paused`() {
        // The row reads paused (Stop stays and closes it) before the attempt hands back a retry.
        val retry = workerCode.substringAfter("if (retryAfterCrash(request.deep, result.status, result.error, runAttemptCount, hasCheckpoint)) {")
            .substringBefore("deliver(request, result)")
        val paused = retry.indexOf("ResearchWork.markPaused(dao, request.runUid)")
        val back = retry.indexOf("return Result.retry()")
        assertTrue("marked paused before the retry: $paused $back", paused in 0 until back)
    }

    @Test
    fun `the worker's idea check starts on the app's scope just before delivery`() {
        // A system stop during the idea judge's call could flip a finished row back to running and
        // make the rerun write the report again: the worker's run skips it. It starts on the app's
        // scope just before the report is delivered, so a stop while posting (the rerun only
        // delivers) cannot lose it either.
        val worker = workerCode
        assertTrue(me.rerere.rikkahub.testsupport.SourcePin.contains(worker, "ideaRevival = null,"))
        val tail = worker
            .substringAfter("if (retryAfterCrash(request.deep, result.status, result.error, runAttemptCount, hasCheckpoint)) {")
            .substringAfter("return Result.retry()")
        val before = tail.substringBefore("deliver(request, result)\n")
        assertTrue(before, me.rerere.rikkahub.testsupport.SourcePin.contains(before, "inBackground = true,"))
        assertTrue(before, me.rerere.rikkahub.testsupport.SourcePin.contains(before, "reviveIdeasAfterRun("))
        val after = tail.substringAfter("deliver(request, result)\n").substringBefore("return Result.success()")
        assertFalse(after, me.rerere.rikkahub.testsupport.SourcePin.contains(after, "reviveIdeasAfterRun("))
    }
}
