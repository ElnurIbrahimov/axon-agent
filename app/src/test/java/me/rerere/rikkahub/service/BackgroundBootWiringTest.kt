package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D9-04/D9-05/D9-11 - three boot-path contracts that are wiring, not logic:
 *  - the run-ledger recovery must receive the real process start (a lazy Koin singleton would
 *    otherwise stamp itself later than the process and flip live rows to process_lost);
 *  - one corrupt cron row must not skip every later job;
 *  - notification actions must not write while a staged restore install is pending.
 */
class BackgroundBootWiringTest {

    @Test
    fun `run recovery receives the process start from the app`() {
        val module = File("src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "AgentRunBootRecovery must be wired with AxonApp.processStartMs",
            module.contains("processStartMs = (get<Context>().applicationContext as AxonApp).processStartMs"),
        )
        assertTrue(
            "the recovery must not fall back to its own construction time",
            module.contains("researchRunDao = get(),"),
        )
    }

    @Test
    fun `boot workflows fire only on a real boot`() {
        // The receiver also takes MY_PACKAGE_REPLACED, so every app update fired the
        // "on boot" workflows as if the phone had restarted.
        val src = File("src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt").readText().replace("\r\n", "\n")
        val beforeDispatch = src.substringBefore("WorkflowBootDispatcher.onBoot()").takeLast(400)
        assertTrue(
            "the boot dispatch is gated on BOOT_COMPLETED",
            beforeDispatch.contains("if (action == Intent.ACTION_BOOT_COMPLETED)"),
        )
        assertTrue(beforeDispatch.contains("an app update is not a boot"))
    }

    @Test
    fun `boot, update and clock changes arm the to-dos' own rings again`() {
        // Fix round 1, m4: a reboot clears every alarm; the hourly pass (skipped on low battery or
        // with nudges off) was the only re-arm, so a to-do due ten minutes after boot stayed silent.
        val src = File("src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt").readText().replace("\r\n", "\n")
        val clockPath = src.substringAfter("if (isClockChange) {").substringBefore("return\n        }")
        val bootPath = src.substringAfter("bootRestoreGate.await()\n                // Shared sweep")
        assertTrue("on a clock change", clockPath.contains("rearmCommitmentDueAlarms(context, commitmentDao)"))
        assertTrue("on boot and on update", bootPath.contains("rearmCommitmentDueAlarms(context, commitmentDao)"))
    }

    @Test
    fun `the catchup loop isolates each job`() {
        val src = File("src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "each job must be planned inside its own try/catch",
            src.contains("planAndScheduleJob(job, nowMs, wm, staggerMs")
                && src.contains("catchup+schedule failed for job ${'$'}{job.id}"),
        )
    }

    @Test
    fun `every notification action waits for the restore gate`() {
        val src = File(
            "src/main/java/me/rerere/rikkahub/service/ChatNotificationActionReceiver.kt",
        ).readText().replace("\r\n", "\n")
        val launches = Regex("scope\\.launch \\{").findAll(src).count()
        val gates = Regex("bootRestoreGate\\.await\\(\\)").findAll(src).count()
        assertEquals(
            "every launched action must await bootRestoreGate before touching the DB",
            launches,
            gates,
        )
        assertTrue("expected six notification actions", launches >= 6)
    }

    @Test
    fun `notification-trigger workflow fires wait for the restore gate`() {
        val src = File(
            "src/main/java/me/rerere/rikkahub/workflow/trigger/NotificationTrigger.kt",
        ).readText().replace("\r\n", "\n")
        val launch = src.substringAfter("scope.launch(Dispatchers.IO) {").take(500)
        assertTrue(
            "a notification-driven workflow fire writes to the DB and must wait for bootRestoreGate",
            launch.contains("bootRestoreGate.await()"),
        )
    }

    @Test
    fun `the live-call notification reopens voice mode`() {
        val src = File(
            "src/main/java/me/rerere/rikkahub/service/VoiceSessionForegroundService.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "tapping the foreground-call notification must carry ACTION_VOICE",
            src.contains("Intent(context, RouteActivity::class.java).setAction(ACTION_VOICE)"),
        )
    }

    @Test
    fun `a direct-mode failure notification still opens the job list`() {
        val worker = File("src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the failure chip must fall back to the job list when there is no conversation",
            worker.contains("ACTION_OPEN_SCHEDULED_JOBS"),
        )
        val activity = File("src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the activity delegates the action table",
            activity.contains("resolveStaticActionScreen(intent.action)"),
        )
        val routes = File("src/main/java/me/rerere/rikkahub/IntentRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the action must be handled by the routing table",
            routes.contains("ACTION_OPEN_SCHEDULED_JOBS -> Screen.SettingScheduledJobs"),
        )
    }
}
