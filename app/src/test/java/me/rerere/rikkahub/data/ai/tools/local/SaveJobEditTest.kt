package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import androidx.room.Room
import androidx.work.WorkInfo
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.service.CronJobScheduler
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * saveJobEdit is edit_job's body, shared with the job screen's editor: a new time is stored and
 * re-armed with the run counters kept, a blank prompt is refused before anything is stored, and a
 * fire that is running is not cancelled by the edit. Real WorkManager here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SaveJobEditTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var repo: ScheduledJobRepository
    private lateinit var scheduler: CronJobScheduler

    @Before
    fun setUp() {
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
        scheduler = CronJobScheduler(context, repo)
    }

    @After
    fun tearDown() {
        db.close()
        TestWorkManager.shutdown(context)
    }

    private val job = ScheduledJobEntity(
        id = "job-1",
        name = "Morning plan",
        prompt = "Plan the day for Leonie",
        assistantId = "assistant-1",
        scheduleType = "cron",
        cronExpression = "0 8 * * *",
        timezone = "UTC",
        createdAtMs = 1L,
        runsSoFar = 7,
        lastRunAtMs = 2_000L,
    )

    private fun states() = TestWorkManager.infos(context, "cron_job_job-1").map { it.id to it.state }

    @Test
    fun `a new time is stored and re-armed, and the counters are kept`() = runBlocking {
        repo.upsert(job)
        scheduler.schedule(job)

        val outcome = saveJobEdit(repo, scheduler, job, buildJsonObject { put("cron_expression", "30 7 * * MON-FRI") }) { emptyList() }

        assertTrue(outcome.toString(), outcome is JobEditOutcome.Saved)
        val stored = repo.getById(job.id)!!
        assertEquals("30 7 * * MON-FRI", stored.cronExpression)
        assertEquals(7, stored.runsSoFar)
        assertEquals(2_000L, stored.lastRunAtMs)
        assertEquals("Plan the day for Leonie", stored.prompt)
        val next = Instant.ofEpochMilli(stored.nextRunAtMs!!).atZone(ZoneOffset.UTC)
        assertEquals(7, next.hour)
        assertEquals(30, next.minute)
        assertTrue(next.dayOfWeek.value in 1..5)
        assertEquals("one fire waits under the job's name", 1, states().count { it.second == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `a blank prompt is refused and nothing is stored`() = runBlocking {
        repo.upsert(job)

        val outcome = saveJobEdit(repo, scheduler, job, buildJsonObject { put("prompt", "   ") }) { emptyList() }

        assertEquals("mutual_exclusive", (outcome as JobEditOutcome.Refused).code)
        assertEquals("Plan the day for Leonie", repo.getById(job.id)!!.prompt)
    }

    @Test
    fun `a schedule with no upcoming run is refused before anything is stored`() = runBlocking {
        // Its window already ended, so no new time can give it another run.
        val ended = job.copy(endAtUnixMs = System.currentTimeMillis() - 60_000L)
        repo.upsert(ended)

        val outcome = saveJobEdit(repo, scheduler, ended, buildJsonObject { put("cron_expression", "0 9 * * *") }) { emptyList() }

        assertEquals("no_upcoming_run", (outcome as JobEditOutcome.Refused).code)
        assertEquals("0 8 * * *", repo.getById(job.id)!!.cronExpression)
    }

    @Test
    fun `an edit while the job's fire is running leaves that fire alone`() = runBlocking {
        repo.upsert(job)
        scheduler.schedule(job)
        TestWorkManager.runPending(context, "cron_job_job-1")
        val running = states()
        assertEquals(WorkInfo.State.RUNNING, running.single().second)

        val outcome = saveJobEdit(repo, scheduler, job, buildJsonObject { put("prompt", "Plan the day for Leonie and Sam") }) { emptyList() }

        assertTrue(outcome is JobEditOutcome.Saved)
        assertEquals("Plan the day for Leonie and Sam", repo.getById(job.id)!!.prompt)
        assertEquals("its own end re-arms from the edited row", running, states())
    }
}
