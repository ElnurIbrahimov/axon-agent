package me.rerere.rikkahub

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cron-ledger sweep wiring pins: the shared sweep must run at BOTH the boot receiver and
 * every app start, and the receiver must delegate to it rather than carrying its own copy.
 */
class CronRunSweepWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `app start sweeps stranded cron rows`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        val uses = Regex(Regex.escape("sweepStrandedCronRunRows()")).findAll(app).count()
        assertTrue("definition + call (uses=$uses)", uses >= 2)
        assertTrue(app.contains("CronRunSweep.sweepAndNotify"))
    }

    @Test
    fun `boot receiver delegates to the shared sweep`() {
        val receiver = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt").readText().replace("\r\n", "\n")
        // The call site gained named args + processStartMs in the L10 10-BG-03 round; the
        // pin tracks the delegation intent, not the exact argument spelling.
        assertTrue(receiver.contains("CronRunSweep.sweepAndNotify("))
        assertTrue(receiver.contains("processStartMs ="))
        assertFalse(receiver.contains("private suspend fun sweepStrandedRunRows"))
        assertFalse(receiver.contains("private fun postFailureNotification"))
    }

    @Test
    fun `worker cancellation heals the chip, row, ledger and schedule`() {
        // Ten-lens 2026-10-11 L8-01 + L8-02 - a WM-stopped worker must not leave the
        // ongoing chip, an unfinished row, an open ledger or an un-re-armed schedule.
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(worker.contains("outcome = \"cancelled\""))
        assertTrue(worker.contains("cancel-path run row write failed"))
        assertTrue(worker.contains("cancel-path ledger write failed"))
        assertTrue(worker.contains("cancel-path re-arm failed"))
        assertTrue(worker.contains("stopGeneration failed on cancel"))
    }

    @Test
    fun `max-runs counting requires a finished row`() {
        // Ten-lens 2026-10-11 L8-04.
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/ScheduledJobRunDao.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("AND finishedAtMs IS NOT NULL"))
    }
}
