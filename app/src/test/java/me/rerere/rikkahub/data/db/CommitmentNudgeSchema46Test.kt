package me.rerere.rikkahub.data.db

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Commitment nudges (v46) - the nudge worker, its toggle, the deep link and the page row are wired.
 * The nudged_at column itself is checked by MigrationChainRobolectricTest.
 */
class CommitmentNudgeSchema46Test {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from " + System.getProperty("user.dir"))
    }

    @Test
    fun `worker, toggle, deep link and page row are wired`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("startCommitmentNudgeWorkerIfEnabled()"))
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("resolveDeepLinkScreen("))
        assertTrue(activity.contains("me.rerere.rikkahub.service.EXTRA_OPEN_COMMITMENTS"))
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/IntentRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("openCommitments -> Screen.Commitments"))
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("fun schedule(context: Context)"))
        assertTrue(worker.contains("fun cancel(context: Context)"))
        assertTrue(worker.contains("enqueueUniquePeriodicWork"))
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/commitments/CommitmentsVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("fun setNudgesEnabled(enabled: Boolean)"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/commitments/CommitmentsPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("R.string.commitments_nudges_title"))
        assertTrue(page.contains("vm::setNudgesEnabled"))
    }

    @Test
    fun `calendar cues run whether nudges are on or off, at any hour`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt").readText().replace("\r\n", "\n")
        val pass = worker.indexOf("intentionFirer.calendarPass(now)")
        val paused = worker.indexOf("if (automationsPaused(settings)) return Result.success()")
        val toggle = worker.indexOf("if (!settings.commitmentNudgesEnabled)")
        val hours = worker.indexOf("NUDGE_WINDOW_START_HOUR ||")
        assertTrue("calendarPass(now) must run once", pass >= 0 && worker.indexOf("calendarPass(", pass + "intentionFirer.calendarPass(now)".length) < 0)
        assertTrue("Pause automations still stops it", paused in 0 until pass)
        assertTrue("before the nudge toggle", toggle > pass)
        assertTrue("before the hour gate", hours > pass)
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue("the worker is always scheduled", app.contains("CommitmentNudgeWorker.schedule(this@AxonApp)"))
        assertTrue("and never cancelled at start", !app.contains("CommitmentNudgeWorker.cancel("))
    }
}
