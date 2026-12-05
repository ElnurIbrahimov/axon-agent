package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.service.CronExpressionParser
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.service.estimateRunsPerDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `@every` becomes a `*` step cron field that restarts every hour or day, so a value that does
 * not divide the next unit fires unevenly: `@every 45m` runs at :00 and :45 (48 a day, not 32)
 * and `@every 5400s` falls into the hourly bucket. New jobs are refused such values; rows already
 * stored keep parsing exactly as before.
 */
class ScheduleJobEveryValidationTest {

    private fun job(cron: String): JsonObject = buildJsonObject {
        put("name", "test")
        put("mode", "llm")
        put("schedule_type", "cron")
        put("cron_expression", cron)
        put("prompt", "do a thing")
    }

    @Test
    fun `an uneven @every is refused when a job is created`() {
        for (expr in listOf("@every 45m", "@every 5400s", "@every 7m", "@every 5h", "@every 90s")) {
            assertEquals(expr, "uneven_every", ScheduleJobValidator.validate(job(expr), emptyList())?.code)
        }
        assertEquals(
            "45m doesn't divide an hour evenly - use 30m or 1h, or a cron expression",
            ScheduleJobValidator.validate(job("@every 45m"), emptyList())?.detail,
        )
        assertEquals(
            "5400s doesn't divide a day evenly - use 1h or 2h, or a cron expression",
            ScheduleJobValidator.validate(job("@every 5400s"), emptyList())?.detail,
        )
    }

    @Test
    fun `an even @every is accepted`() {
        for (expr in listOf("@every 15m", "@every 30m", "@every 2h", "@every 3600s", "@every 60s", "@every 7200s", "@every 12h")) {
            assertNull(expr, ScheduleJobValidator.validate(job(expr), emptyList()))
        }
        assertNull("not @every at all", ScheduleJobValidator.validate(job("*/45 * * * *"), emptyList()))
    }

    @Test
    fun `stored uneven expressions keep parsing and scheduling`() {
        for (expr in listOf("@every 45m", "@every 5400s", "@every 7m")) {
            assertTrue(expr, CronExpressionParser.parse(expr).isSuccess)
            val stored = ScheduledJobEntity(
                id = "legacy", name = "n", assistantId = "a", scheduleType = "cron",
                cronExpression = expr, createdAtMs = 0L,
            )
            assertNotNull(expr, CronJobScheduler.nextRunMs(stored, 1_700_000_000_000L))
        }
    }

    @Test
    fun `the daily estimate counts what really fires`() {
        assertEquals(48, estimateRunsPerDay("cron", "@every 30m"))
        assertEquals("legacy 45m fires at :00 and :45", 48, estimateRunsPerDay("cron", "@every 45m"))
        assertEquals(96, estimateRunsPerDay("cron", "@every 15m"))
        assertEquals("minutes 0, 7, ... 56", 216, estimateRunsPerDay("cron", "@every 7m"))
        assertEquals("5400s runs hourly", 24, estimateRunsPerDay("cron", "@every 5400s"))
        assertEquals("hours 0, 5, 10, 15, 20", 5, estimateRunsPerDay("cron", "@every 5h"))
        assertEquals("60m is hourly now that the parser accepts it", 24, estimateRunsPerDay("cron", "@every 60m"))
        assertEquals("24h is daily", 1, estimateRunsPerDay("cron", "@every 24h"))
        assertNull("the parser rejects 61m", estimateRunsPerDay("cron", "@every 61m"))
    }
}
