package me.rerere.rikkahub.workflow.execution

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.1/P1.3.3 - workflow runs persist a row at fire-start (not only at
 * the end), have an overall budget + wake lock, and a boot sweep closes rows a killed
 * process left RUNNING. Long cron/workflow background runs are promoted to foreground
 * workers. Android/WorkManager/Room surfaces are pinned at source level.
 */
class WorkflowRunLifecycleTest {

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
    fun `a running row is written before the first action and closed in place`() {
        val engine = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt",
        ).readText().replace("\r\n", "\n")
        val beginIndex = engine.indexOf("repository.beginFire(workflowId, firedAtMs)")
        val runIndex = engine.indexOf("actionRunner.run(def.actions, tools, recordedGrant = def.recordedGrant, extras = extras)")
        assertTrue("the row is begun", beginIndex >= 0)
        assertTrue("the row is begun before execution", runIndex > beginIndex)
        assertTrue("the run row is passed to the persistence path", engine.contains("result.summary, ledgerId, runRowId)"))
        val persist = engine.substringAfter("private suspend fun persistAndReturn(")
            .substringBefore("if (status == WorkflowRunStatus.FAILED)")
        assertTrue("a begun run is finished, not duplicated", persist.contains("repository.finishFire("))
        assertTrue("skip/legacy paths still insert", persist.contains("repository.recordFire("))
        assertTrue("finish updates by rowId", persist.contains("rowId = runRowId"))
    }

    @Test
    fun `a step's args are filled with trigger values encoded inside urls`() {
        val engine = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(engine.contains("val args = me.rerere.rikkahub.workflow.execution.fillStepArgs(action.tool, action.args, stepContext)"))
    }

    @Test
    fun `the engine holds a bounded wake lock and an overall run budget`() {
        val engine = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("wake lock helper exists", engine.contains("acquireWorkflowWakeLock()"))
        assertTrue(engine.contains("PARTIAL_WAKE_LOCK"))
        assertTrue("wake lock is bounded", engine.contains("it.acquire(WORKFLOW_MAX_RUN_MS + 30_000L)"))
        assertTrue("wake lock is released in finally", engine.contains("wakeLock?.takeIf { it.isHeld }?.release()"))
        assertTrue("overall budget exists", engine.contains("withTimeoutOrNull(WORKFLOW_MAX_RUN_MS)"))
        assertTrue("timeout is recorded as a failed run", engine.contains("run_timeout: exceeded"))
        assertTrue("budget constant", engine.contains("internal const val WORKFLOW_MAX_RUN_MS = 10L * 60_000L"))
    }

    @Test
    fun `the repository can begin, finish and sweep runs`() {
        val repository = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/repository/WorkflowRepository.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(repository.contains("suspend fun beginFire(workflowId: String, firedAtMs: Long): Long"))
        assertTrue(repository.contains("WorkflowRunStatus.RUNNING.name"))
        assertTrue(repository.contains("suspend fun finishFire("))
        assertTrue(repository.contains("workflowRunDao.updateOutcome("))
        assertTrue(repository.contains("suspend fun recoverOrphanedRuns(keep: List<Long> = emptyList()): Int"))
        assertTrue(repository.contains("workflowRunDao.failAllRunning("))
        assertTrue(repository.contains("\"process_lost: the app was killed before this run finished\""))
        assertTrue(repository.contains("private suspend fun applyProjection("))

        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/db/WorkflowRunDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("suspend fun updateOutcome("))
        assertTrue(dao.contains("WHERE status = 'RUNNING'"))
        assertTrue(dao.contains("suspend fun failAllRunning("))

        val enum = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/model/Workflow.kt").readText().replace("\r\n", "\n")
        val statusLines = enum.substringAfter("enum class WorkflowRunStatus {")
            .substringBefore("}")
            .lines()
            .map { it.trim() }
        assertTrue("RUNNING is a first-class status", statusLines.contains("RUNNING,"))
        assertTrue(
            "RUNNING comes before SUCCESS so a start row is never mapped to a terminal status",
            statusLines.indexOf("RUNNING,") < statusLines.indexOf("SUCCESS,"),
        )

        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue("the boot sweeps include workflow runs", app.contains("sweepOrphanedWorkflowRuns()"))
        // Resumable runs of a dead process and every live run of this one keep their rows.
        assertTrue(app.contains(".recoverOrphanedRuns(keep = (resumable + live).map { it.runRowId })"))
        // A run that died long ago is closed, never resumed late.
        assertTrue(app.contains("open.partition { it.isResumable() && !it.tooLateToResume(now) }"))
        assertTrue(app.contains("repository.closeLateRun(cp.runRowId)"))
    }

    @Test
    fun `long background runs are promoted to foreground workers`() {
        val foreground = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/BackgroundRunForeground.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(foreground.contains("worker.setForeground(foregroundInfo("))
        assertTrue("API 34+ dataSync type declared", foreground.contains("FOREGROUND_SERVICE_TYPE_DATA_SYNC"))
        assertTrue("refusal is logged", foreground.contains("foreground promotion refused"))
        assertTrue("refusal is user-visible", foreground.contains("background_run_fgs_refused_title"))

        val cronWorker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue("cron LLM runs promote themselves", cronWorker.contains("BackgroundRunForeground.promote("))

        val workflowWorker = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/trigger/WorkflowTimeCronWorker.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("workflow fires promote themselves", workflowWorker.contains("BackgroundRunForeground.promote("))

        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(
            "the dataSync FGS permission must be declared for API 34+",
            manifest.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"),
        )
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        listOf(
            "background_run_fgs_title",
            "background_run_fgs_refused_title",
            "background_run_fgs_refused_message",
        ).forEach { key ->
            assertTrue("en strings missing $key", en.contains("name=\"$key\""))
            assertTrue("zh strings missing $key", zh.contains("name=\"$key\""))
        }
    }

    // 2026-10-22 ten-lens L06-4 - a Stop used to unwind past everything: the run row stayed
    // RUNNING, the ledger stayed `running`, the HUD stayed "running", and the abort flag
    // survived so the NEXT fire aborted at its first step boundary.
    @Test
    fun `a cancelled fire closes its rows and releases the abort flag`() {
        val engine = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "cancellation is caught around the action block",
            engine.contains("catch (cancelled: CancellationException)"),
        )
        val handler = engine.substringAfter("catch (cancelled: CancellationException)")
            .substringBefore("throw cancelled")
        assertTrue("the close runs under NonCancellable", handler.contains("withContext(NonCancellable)"))
        assertTrue("the abort flag is released", handler.contains("abortRequested.remove(workflowId)"))
        assertTrue("both rows are closed", handler.contains("persistAndReturn("))
        assertTrue("the HUD entry goes terminal", handler.contains("status = \"cancelled\""))
        assertTrue("cancellation is rethrown", engine.contains("throw cancelled"))
    }

    // 2026-10-22 ten-lens L06-5 - the worker returned success in milliseconds while the fire
    // ran detached, so its foreground-service promotion protected nothing.
    @Test
    fun `the time_cron worker awaits the fire it started`() {
        val trigger = repoFile(
            "app/src/main/java/me/rerere/rikkahub/workflow/trigger/TimeCronTrigger.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("the fire is invoked inline", trigger.contains("cb.onFire(wf.id, wf.trigger)"))
        assertFalse("the fire is not launched detached", trigger.contains("scope.launch("))
    }

    @Test
    fun `the shortcut says when a run did not run, the judge text is true and fireManual is gone`() {
        val shortcut = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowShortcuts.kt").readText().replace("\r\n", "\n")
        assertTrue(shortcut.contains("val outcome = runCatching { engine.fire(id, manual = true) }"))
        assertTrue(shortcut.contains("R.string.workflow_shortcut_not_run"))
        assertTrue(shortcut.contains("withContext(Dispatchers.Main)"))

        val tools = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/tools/WorkflowTools.kt").readText().replace("\r\n", "\n")
        assertFalse("a judge failure drops the notification; it never fails open", tools.contains("It fails open"))
        assertTrue(tools.contains("the notification counts as no match"))

        val registry = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/trigger/TriggerRegistry.kt").readText().replace("\r\n", "\n")
        assertFalse("the dead manual-fire path is gone", registry.contains("fun fireManual("))
    }
}
