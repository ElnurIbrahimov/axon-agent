package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * edit_job against a real job row: a new `@every` that would fire unevenly is refused the same
 * way schedule_job refuses it (ScheduleJobEveryValidationTest), and the stored job is untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EditJobEveryValidationTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var repo: ScheduledJobRepository

    @Before
    fun setUp() {
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
    }

    @After
    fun tearDown() {
        db.close()
        TestWorkManager.shutdown(context)
    }

    private fun edit(args: String) =
        Json.parseToJsonElement(execTool(editJobTool(repo, CronJobScheduler(context, repo)), args)).jsonObject

    private fun storeJob(cron: String) = runBlocking {
        repo.upsert(
            ScheduledJobEntity(
                id = "j1",
                name = "digest",
                prompt = "summarise the news",
                assistantId = "a1",
                scheduleType = "cron",
                cronExpression = cron,
                createdAtMs = 1L,
            ),
        )
    }

    @Test
    fun `an uneven @every is refused when a job is edited`() {
        storeJob("0 9 * * *")

        val result = edit("""{"id":"j1","cron_expression":"@every 45m"}""")

        assertEquals("uneven_every", result["error"]!!.jsonPrimitive.content)
        assertEquals(
            "45m doesn't divide an hour evenly - use 30m or 1h, or a cron expression",
            result["detail"]!!.jsonPrimitive.content,
        )
        assertEquals("the stored job keeps its schedule", "0 9 * * *", runBlocking { repo.getById("j1") }!!.cronExpression)
    }

    @Test
    fun `an even @every is stored, and a stored uneven one survives an unrelated edit`() {
        storeJob("0 9 * * *")
        assertNull(edit("""{"id":"j1","cron_expression":"@every 30m"}""")["error"])
        assertEquals("@every 30m", runBlocking { repo.getById("j1") }!!.cronExpression)

        storeJob("@every 45m")
        assertNull(edit("""{"id":"j1","name":"evening digest"}""")["error"])
        val stored = runBlocking { repo.getById("j1") }!!
        assertEquals("evening digest", stored.name)
        assertEquals("@every 45m", stored.cronExpression)
    }
}
