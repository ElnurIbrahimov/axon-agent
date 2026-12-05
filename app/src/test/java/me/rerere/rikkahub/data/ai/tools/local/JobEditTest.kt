package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M40 - edit_job: pure field application + registration. */
class JobEditTest {

    private fun job() = ScheduledJobEntity(
        id = "j1",
        name = "Morning brief",
        assistantId = "a1",
        scheduleType = "cron",
        createdAtMs = 1_000L,
        cronExpression = "0 8 * * *",
        runsSoFar = 7,
        lastRunAtMs = 2_000L,
        nextRunAtMs = 3_000L,
    )

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `edits apply only for present fields and preserve history`() {
        val edited = applyJobEdit(
            job(),
            buildJsonObject {
                put("name", "Evening brief")
                put("max_runs", 5)
            },
        )
        assertEquals("Evening brief", edited.name)
        assertEquals(5, edited.maxRuns)
        // identity + history survive by construction
        assertEquals("j1", edited.id)
        assertEquals(7, edited.runsSoFar)
        assertEquals(2_000L, edited.lastRunAtMs)
        assertEquals(3_000L, edited.nextRunAtMs)
        // untouched fields keep their values
        assertEquals("0 8 * * *", edited.cronExpression)
        assertEquals("cron", edited.scheduleType)
    }

    @Test
    fun `blank names are ignored and tags join csv`() {
        val edited = applyJobEdit(
            job(),
            buildJsonObject {
                put("name", "   ")
                put("tags", buildJsonArray { add("work"); add("daily") })
            },
        )
        assertEquals("Morning brief", edited.name)
        assertEquals("work,daily", edited.tags)
    }

    @Test
    fun `tool is registered and refuses terminal schedules`() {
        val tool = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/CronJobTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("fun editJobTool("))
        assertTrue(tool.contains("applyJobEdit(job, obj)"))
        assertTrue(tool.contains("\"no_upcoming_run\""))
        val local = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt").readText().replace("\r\n", "\n")
        assertTrue(local.contains("editJobTool(scheduledJobRepository, cronJobScheduler,"))
    }
}
