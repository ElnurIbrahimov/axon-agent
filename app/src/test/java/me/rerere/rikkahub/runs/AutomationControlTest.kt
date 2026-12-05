package me.rerere.rikkahub.runs

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M41 - automation control: real cancel handles + failure notifications. */
class AutomationControlTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `workflow and cron rows are cancellable with real handles`() {
        val runs = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsFormat.kt").readText().replace("\r\n", "\n")
        assertTrue(runs.contains("AgentRunKind.Workflow -> !agentRunStatus(run).isTerminal"))
        assertTrue(runs.contains("AgentRunKind.Cron -> !agentRunStatus(run).isTerminal && cronJobId(run) != null"))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("workflowEngine.requestAbort(run.domainId)"))
        assertTrue(vm.contains("scheduler.cancel(jobId)"))
        assertTrue(vm.contains("workflowEngine: me.rerere.rikkahub.workflow.execution.WorkflowEngine"))
    }

    @Test
    fun `the detail screen carries a health line`() {
        val screen = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobDetailScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(screen.contains("setting_page_scheduled_jobs_health_line"))
        assertTrue(screen.contains("history.take(5)"))
    }

    @Test
    fun `workflow failures notify by default`() {
        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("WorkflowRunStatus.FAILED"))
        assertTrue(engine.contains("workflowFailureNotify"))
        assertTrue(engine.contains("workflow_failure_notif_title"))
        assertTrue(engine.contains("ACTION_OPEN_RUNS"))
        val prefs = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(prefs.contains("val workflowFailureNotify: Boolean = true"))
    }

    @Test
    fun `the automation pause and quiet hours survive a restart (deep-20 C15)`() {
        val prefs = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(prefs.contains("val AUTOMATIONS_PAUSED_UNTIL_MS = longPreferencesKey(\"automations_paused_until_ms\")"))
        assertTrue(prefs.contains("preferences[AUTOMATIONS_PAUSED_UNTIL_MS] = settings.automationsPausedUntilMs"))
        assertTrue(prefs.contains("automationsPausedUntilMs = preferences[AUTOMATIONS_PAUSED_UNTIL_MS] ?: 0L"))
        assertTrue(prefs.contains("preferences[WORKFLOW_FAILURE_NOTIFY] = settings.workflowFailureNotify"))
        assertTrue(prefs.contains("automationQuietStartHour = preferences[AUTOMATION_QUIET_START_HOUR],"))
        val tab = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/backup/tabs/ImportExportTab.kt").readText().replace("\r\n", "\n")
        assertTrue("snapshot toggle must arm the worker", tab.contains("AutoSnapshotRunner.scheduleNext("))
    }
}
