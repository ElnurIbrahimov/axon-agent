package me.rerere.rikkahub.workflow

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 5.1 - Operate HUD wiring: engine live state + abort, runner observer, VM
 * passthrough, the sheet itself, detail-screen hosting, enum + locales.
 */
class OperateWiringTest {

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

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `engine exposes live runs and the abort channel`() {
        val engine = read("app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt")
        assertTrue(engine.contains("val activeRuns: StateFlow<Map<String, LiveRun>>"))
        assertTrue(engine.contains("fun requestAbort(workflowId: String)"))
        assertTrue(engine.contains("fun interface StepObserver"))
        assertTrue(engine.contains("const val ABORTED_ERROR = \"aborted_by_user\""))
        assertTrue(engine.contains("WorkflowRunStatus.ABORTED"))
        val model = read("app/src/main/java/me/rerere/rikkahub/workflow/model/Workflow.kt")
        assertTrue(model.contains("ABORTED"))
    }

    @Test
    fun `view model and detail screen host the HUD`() {
        val vm = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowsViewModel.kt")
        assertTrue(vm.contains("val activeRuns: StateFlow<Map<String, WorkflowEngine.LiveRun>> = engine.activeRuns"))
        assertTrue(vm.contains("fun abort(id: String) = engine.requestAbort(id)"))
        val src = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/OperateSessionSheet.kt")
        assertTrue(src.contains("KeepScreenOn()"))
        assertTrue(src.contains("fun OperateSessionSheet("))
        val detail = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowDetailScreen.kt")
        assertTrue(detail.contains("OperateSessionSheet("))
        assertTrue(detail.contains("vm.abort(workflowId)"))
    }

    @Test
    fun `strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf(
                "operate_step_progress", "operate_abort", "operate_running",
                "operate_running_short", "operate_done", "operate_failed", "operate_aborted", "operate_pending",
            )) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
