package me.rerere.rikkahub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * dig 10 F-2 - the staged restore must never runBlock the main thread again, and the
 * file-touching boot steps must await the restore gate.
 */
class StartupRestoreGateTest {

    private fun app(): String = source("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) {
                return File(dir, relative).readText().replace("\r\n", "\n")
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the notification history is pruned at launch and before the nightly VACUUM`() {
        // The nightly pass needs charging + idle, so the cheap launch sweep prunes too; and the
        // pass prunes before compacting, so the freed pages go in the same night.
        val source = app()
        val runnerStart = source.indexOf("private fun runUserLaunchSweeps() {")
        val runnerBody = source.substring(runnerStart, source.indexOf("\n    }", runnerStart))
        assertTrue(runnerBody.contains("pruneNotificationHistory()"))
        assertTrue(source.contains("get<me.rerere.rikkahub.data.notifications.NotificationHistoryStore>().prune()"))
        val nightly = source("app/src/main/java/me/rerere/rikkahub/data/db/DatabaseMaintenance.kt")
        val prune = nightly.indexOf("NotificationHistoryStore>().prune()")
        val vacuum = nightly.indexOf("DatabaseMaintenance.compactIfNeeded(")
        assertTrue("the history prune runs before compactIfNeeded ($prune, $vacuum)", prune in 0 until vacuum)
    }

    @Test
    fun `staged restore never blocks the main thread`() {
        val source = app()
        assertFalse("AxonApp must not runBlock the launch", source.contains("runBlocking("))
        assertTrue(source.contains("internal val bootRestoreGate = kotlinx.coroutines.CompletableDeferred<Unit>()"))
        assertTrue(source.contains("bootRestoreGate.complete(Unit)"))
    }

    @Test
    fun `file-touching boot steps await the restore gate`() {
        val source = app()
        val gated = source.split("bootRestoreGate.await()").size - 1
        assertTrue("at least the tmp sweep + orphan sweep + DB maintenance are gated", gated >= 2)
        assertTrue(source.contains("pruneStaleTempArchives"))
        assertTrue(source.contains("sweepOrphanHeadlessConversations"))
        assertTrue(source.contains("runDatabaseMaintenance"))
    }

    @Test
    fun `launch sweeps run on first foreground, not on process start`() {
        // dig 10 F-3
        val source = app()
        assertTrue(source.contains("ProcessLifecycleOwner.get().lifecycle.addObserver"))
        assertTrue(source.contains("runUserLaunchSweeps()"))
        // The sweep cluster must live inside the runner: exactly one call site per member.
        val runnerStart = source.indexOf("private fun runUserLaunchSweeps() {")
        assertTrue(runnerStart > 0)
        val runnerBody = source.substring(runnerStart, source.indexOf("\n    }", runnerStart))
        for (member in listOf(
            "deleteTempFiles()",
            "sweepStrandedCronRunRows()",
            "runAgentRunBootRecovery()",
            "incrementLaunchCount()",
            "sweepLocalLlmNativeCrashes()",
        )) {
            // One definition + exactly one call site, and that call site is the runner.
            org.junit.Assert.assertEquals(
                "$member must have exactly one definition plus one call site",
                2,
                source.split(member).size - 1,
            )
            assertTrue("$member must be called inside runUserLaunchSweeps", runnerBody.contains(member))
        }
    }
}
