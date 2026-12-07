package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import androidx.work.WorkInfo
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The on/off switch on the jobs screens goes through the scheduler: off cancels what is pending and
 * clears the next run at once, on re-arms from the row, and a job that can never fire again stays
 * off. Only the `enabled` column is written. Real WorkManager here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronSwitchTest {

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

    private fun cronJob(id: String) = ScheduledJobEntity(
        id = id,
        name = "Plant reminder",
        prompt = "Remind Dana to water the plants",
        assistantId = "a",
        scheduleType = "cron",
        cronExpression = "0 9 * * *",
        createdAtMs = 1L,
    )

    private fun waiting(id: String) = TestWorkManager.infos(context, "cron_job_$id").filter { it.state == WorkInfo.State.ENQUEUED }

    @Test
    fun `turning a job off cancels its pending fire and clears its next run`() = runBlocking {
        val job = cronJob("j1")
        repo.upsert(job)
        scheduler.schedule(job)
        assertEquals(1, waiting("j1").size)

        assertTrue(scheduler.setEnabled("j1", false))

        val row = repo.getById("j1")!!
        assertFalse(row.enabled)
        assertNull(row.nextRunAtMs)
        assertTrue("nothing is left to fire", TestWorkManager.infos(context, "cron_job_j1").all { it.state.isFinished })
    }

    @Test
    fun `turning it back on re-arms it from the row and keeps its counters`() = runBlocking {
        repo.upsert(cronJob("j2").copy(enabled = false, runsSoFar = 4, lastRunAtMs = 1_000L))

        assertTrue(scheduler.setEnabled("j2", true))

        val row = repo.getById("j2")!!
        assertTrue(row.enabled)
        assertNotNull(row.nextRunAtMs)
        assertEquals(4, row.runsSoFar)
        assertEquals(1_000L, row.lastRunAtMs)
        assertEquals(1, waiting("j2").size)
    }

    @Test
    fun `a job whose window ended stays off`() = runBlocking {
        repo.upsert(cronJob("j3").copy(enabled = false, endAtUnixMs = System.currentTimeMillis() - 60_000L))

        assertFalse(scheduler.setEnabled("j3", true))

        assertFalse(repo.getById("j3")!!.enabled)
        assertTrue(waiting("j3").isEmpty())
        assertFalse("no such job", scheduler.setEnabled("missing", true))
    }

    @Test
    fun `turning a job on leaves a fire that is still running alone`() = runBlocking {
        val job = cronJob("j4")
        repo.upsert(job)
        scheduler.schedule(job)
        TestWorkManager.runPending(context, "cron_job_j4")
        val running = TestWorkManager.infos(context, "cron_job_j4").map { it.id to it.state }
        assertEquals(WorkInfo.State.RUNNING, running.single().second)
        // The run turned its own job off (an automatic pause) and is still finishing.
        repo.setEnabled("j4", false)

        assertTrue(scheduler.setEnabled("j4", true))

        assertTrue(repo.getById("j4")!!.enabled)
        assertEquals(
            "the running fire survives; its own end re-arms from the row",
            running,
            TestWorkManager.infos(context, "cron_job_j4").map { it.id to it.state },
        )
    }
}
