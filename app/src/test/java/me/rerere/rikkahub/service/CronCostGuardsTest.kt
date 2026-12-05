package me.rerere.rikkahub.service

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.7 - cron cost guards: per-job daily run cap, day-window math, and the
 * save-time daily-call estimate/warning.
 */
class CronCostGuardsTest {

    @Test
    fun `the daily window starts at local midnight`() {
        val zone = ZoneId.of("Asia/Baku")
        val now = java.time.ZonedDateTime.of(2026, 10, 18, 20, 30, 0, 0, zone).toInstant().toEpochMilli()
        val start = dailyCapStartMs(now, zone)
        val expected = java.time.ZonedDateTime.of(LocalDate.of(2026, 10, 18), java.time.LocalTime.MIDNIGHT, zone)
            .toInstant().toEpochMilli()
        assertEquals(expected, start)
        assertTrue(start < now)
    }

    @Test
    fun `a daily cap only applies when configured and reached`() {
        assertFalse("unset cap is disabled", dailyCapReached(null, 10_000))
        assertFalse("zero cap is disabled", dailyCapReached(0, 10_000))
        assertFalse("negative cap is disabled", dailyCapReached(-3, 10_000))
        assertFalse(dailyCapReached(5, 4))
        assertTrue("equality counts as reached", dailyCapReached(5, 5))
        assertTrue(dailyCapReached(5, 6))
    }

    @Test
    fun `every-interval cadences estimate the daily call count`() {
        assertEquals(1440, estimateRunsPerDay("cron", "@every 60s"))
        assertEquals(1440, estimateRunsPerDay("cron", "@every 90s"))
        assertEquals(1440, estimateRunsPerDay("cron", "@every 1m"))
        assertEquals(24, estimateRunsPerDay("cron", "@every 3600s"))
        assertEquals(12, estimateRunsPerDay("cron", "@every 2h"))
        assertEquals(1, estimateRunsPerDay("once", null))
        assertNull("an invalid cadence has no estimate", estimateRunsPerDay("cron", "@every 5s"))
        assertNull(estimateRunsPerDay("cron", null))
    }

    @Test
    fun `an even hour or a day written in minutes or hours estimates like its seconds spelling`() {
        // On the hour the next-day simulation counted 23 for hourly and 11 for two-hourly: the
        // estimate now reads these spellings directly, as it reads @every 3600s.
        val onTheHour = java.time.ZonedDateTime.of(2026, 6, 1, 12, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        fun estimate(expr: String) = estimateRunsPerDay("cron", expr, "UTC", onTheHour)
        assertEquals(estimate("@every 3600s"), estimate("@every 60m"))
        assertEquals(24, estimate("@every 60m"))
        assertEquals(12, estimate("@every 120m"))
        assertEquals(4, estimate("@every 360m"))
        assertEquals(1, estimate("@every 1440m"))
        assertEquals(1, estimate("@every 24h"))
        assertNull("a value the parser refuses has no estimate", estimate("@every 90m"))
        assertNull(estimate("@every 25h"))
    }

    @Test
    fun `cron expressions are simulated over the next day`() {
        val estimate = estimateRunsPerDay(
            scheduleType = "cron",
            cronExpression = "0 * * * *",
            timezone = "UTC",
        )
        assertTrue("hourly cron ~24 runs/day, got $estimate", estimate in 23..24)
    }

    @Test
    fun `short cadences warn and long ones stay quiet`() {
        val warning = dailyRunEstimateWarning("cron", "@every 1m")
        assertTrue("an every-minute job must warn", warning != null)
        assertTrue(warning!!.contains("1440"))
        assertTrue(warning.contains("max_runs_per_day"))
        assertTrue("a once job does not warn", dailyRunEstimateWarning("once", null) == null)
        assertTrue(
            "an hourly job stays under the threshold",
            dailyRunEstimateWarning("cron", "@every 1h") == null,
        )
    }

    @Test
    fun `the job schema, entity, enforcement and migration are wired`() {
        val tool = java.io.File(
            "src/main/java/me/rerere/rikkahub/data/ai/tools/local/CronJobTool.kt",
        ).takeIf { it.exists() } ?: java.io.File(
            "../app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/CronJobTool.kt",
        )
        val source = tool.readText().replace("\r\n", "\n")
        assertTrue(source.contains("max_runs_per_day"))
        assertTrue(source.contains("ValidationError(\"max_runs_per_day_invalid\""))
        assertTrue(source.contains("maxRunsPerDay = (obj[\"max_runs_per_day\"]"))
        assertTrue(source.contains("ScheduleJobValidator.costWarnings(obj)"))

        val entity = java.io.File("src/main/java/me/rerere/rikkahub/data/db/entity/ScheduledJobEntity.kt")
            .takeIf { it.exists() }!!
            .readText().replace("\r\n", "\n")
        assertTrue(entity.contains("val maxRunsPerDay: Int? = null"))

        val worker = java.io.File("src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt")
            .takeIf { it.exists() }!!
            .readText().replace("\r\n", "\n")
        assertTrue(worker.contains("dailyCapReached(job.maxRunsPerDay, startedToday)"))
        assertTrue(worker.contains("countStartedSince(jobId, dayStartMs)"))
        assertTrue(worker.contains("skipped_daily_cap"))
        assertTrue("a capped slot re-arms the schedule", worker.contains("context = \"daily-cap\""))

        val database = java.io.File("src/main/java/me/rerere/rikkahub/data/db/AppDatabase.kt")
            .takeIf { it.exists() }!!
            .readText().replace("\r\n", "\n")
        // audit/rooms P1 - this pin used to spell `version = 54` / `DATABASE_SCHEMA_VERSION = 54`,
        // so every schema bump broke a test about cron columns. Pin the CONTRACT instead: the
        // runtime constant equals whatever `version =` says, and the 53->54 hop (the cron round's
        // own migration) is still registered.
        val currentVersion = Regex("""version = (\d+),""").find(database)!!.groupValues[1]
        assertTrue(
            "DATABASE_SCHEMA_VERSION must equal version = $currentVersion",
            database.contains("const val DATABASE_SCHEMA_VERSION = $currentVersion"),
        )
        assertTrue(database.contains("AutoMigration(from = 53, to = 54)"))

        val reconciler = java.io.File("src/main/java/me/rerere/rikkahub/data/db/ImportedDatabaseReconciler.kt")
            .takeIf { it.exists() }!!
            .readText().replace("\r\n", "\n")
        assertTrue(
            "the imported-database reconciler must create the new column",
            reconciler.contains("`maxRunsPerDay` INTEGER"),
        )
    }
}
