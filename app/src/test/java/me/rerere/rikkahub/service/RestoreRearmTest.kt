package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.file.Files

/**
 * R7.1: after a restore swapped the database, the restored scheduled jobs and workflow time
 * triggers were never armed, so they stayed silent until the phone rebooted.
 */
class RestoreRearmTest {

    /** Wave 2 (Z1-C m5): a restore re-arms the to-dos' due alarms too, not only jobs and triggers. */
    @Test
    fun `a restore's marker arms the jobs, the time triggers and the to-dos once`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("rearm").toFile()
        val marker = java.io.File(dir, CRON_REARM_MARKER).apply { writeText("1") }
        val calls = mutableListOf<String>()

        rearmAfterRestore(marker, rearmJobs = { calls += "jobs" }, rearmTriggers = { calls += "triggers" }, rearmTodos = { calls += "todos" })
        rearmAfterRestore(marker, rearmJobs = { calls += "jobs" }, rearmTriggers = { calls += "triggers" }, rearmTodos = { calls += "todos" })

        assertEquals(listOf("jobs", "triggers", "todos"), calls)
        assertFalse(marker.exists())
        dir.deleteRecursively()
    }
}
