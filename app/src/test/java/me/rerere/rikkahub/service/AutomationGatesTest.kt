package me.rerere.rikkahub.service

import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M46 - pure automation gates (pause + quiet hours) and their wiring. */
class AutomationGatesTest {

    private val utc = ZoneId.of("UTC")
    private val hour = 60L * 60 * 1000

    private fun at(h: Int, m: Int = 0): Long =
        LocalDateTime.of(2026, 6, 1, h, m).atZone(utc).toInstant().toEpochMilli()

    @Test
    fun `pause pushes every fire to the pause end`() {
        val next = at(10)
        val pauseUntil = at(12)
        // cron and once both defer TO the pause end: 12:00 - 09:00 = 3h of delay
        assertEquals(3 * hour, effectiveRunDelayMs(next, at(9), pauseUntil, null, null, "cron", utc))
        assertEquals(3 * hour, effectiveRunDelayMs(next, at(9), pauseUntil, null, null, "once", utc))
    }

    @Test
    fun `a pause in the past changes nothing`() {
        val next = at(10)
        assertEquals(hour, effectiveRunDelayMs(next, at(9), at(8), null, null, "cron", utc))
    }

    @Test
    fun `quiet hours defer cron to the window end but never once-fires`() {
        val next = at(23)
        // cron fire inside 22..07 defers to the next 07:00 (8.5h from 22:30)
        val cronDelay = effectiveRunDelayMs(next, at(22, 30), 0L, 22, 7, "cron", utc)
        assertEquals((8 * hour) + (30L * 60 * 1000), cronDelay)
        // an explicit once-moment is the user's intent: quiet hours do not touch it
        val onceDelay = effectiveRunDelayMs(next, at(22, 30), 0L, 22, 7, "once", utc)
        assertEquals(30L * 60 * 1000, onceDelay)
    }

    @Test
    fun `quiet helpers handle wrap, day hops and the off state`() {
        // 02:00 sits in the 22..07 wrap window -> same-day 07:00
        assertEquals(at(7), pushOutOfQuietHours(at(2), 22, 7, utc))
        // 23:00 sits in it too but its exit is the NEXT day
        assertEquals(at(7) + 24 * hour, pushOutOfQuietHours(at(23), 22, 7, utc))
        assertEquals(at(12), pushOutOfQuietHours(at(12), 22, 7, utc))
        // start == end means the window is off
        assertEquals(0L, effectiveRunDelayMs(at(12), at(12), 0L, 9, 9, "cron", utc))
    }

    @Test
    fun `scheduler, copy, and UI are wired`() {
        val scheduler = File("src/main/java/me/rerere/rikkahub/service/CronJobScheduler.kt").readText().replace("\r\n", "\n")
        assertTrue(scheduler.contains("effectiveRunDelayMs("))
        assertTrue(scheduler.contains("quietHoursProvider()"))
        val tool = File("src/main/java/me/rerere/rikkahub/data/ai/tools/local/CronJobTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("Settings > MCP"))
        val screen = File("src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobsScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(screen.contains("PauseAutomationsRow"))
        assertTrue(screen.contains("scheduled_jobs_pause_1h"))
    }
}
