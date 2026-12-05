package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import androidx.work.WorkInfo
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A one-time job arms two things for the same moment: a WorkManager fallback and an exact alarm.
 * The alarm's wake-up enqueued its fire with KEEP on the fallback's unique name, and the fallback
 * is always still waiting when the alarm rings, so KEEP dropped the alarm's request every time:
 * the "exact" job fired only when the inexact fallback got round to it. Real WorkManager here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronExactAlarmFireTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var repo: ScheduledJobRepository
    private lateinit var scheduler: CronJobScheduler
    private val workName = "cron_job_once1"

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

    private suspend fun armOnceJob(): ScheduledJobEntity {
        val job = ScheduledJobEntity(
            id = "once1",
            name = "reminder",
            prompt = "remind me",
            assistantId = "a",
            scheduleType = "once",
            atUnixMs = System.currentTimeMillis() + 60 * 60_000L,
            createdAtMs = 1L,
        )
        repo.upsert(job)
        scheduler.schedule(job)
        return job
    }

    @Test
    fun `the alarm runs a waiting job now, exactly once`() = runBlocking {
        TestWorkManager.park = false
        armOnceJob()
        val fallback = TestWorkManager.infos(context, workName).single()
        assertEquals("precondition: the fallback waits for its delay", WorkInfo.State.ENQUEUED, fallback.state)
        assertTrue(TestWorkManager.started.isEmpty())

        scheduler.triggerNaturalFireNow("once1")
        assertTrue("a model run waits for the network", TestWorkManager.started.isEmpty())
        TestWorkManager.networkUp(context, workName)

        assertEquals("the alarm's fire ran once the network was up", 1, TestWorkManager.started.size)
        val fired = TestWorkManager.started.single()
        assertEquals("once1", fired.getString(CronJobWorker.KEY_JOB_ID))
        assertFalse("it is the natural fire, not a manual one", fired.getBoolean(CronJobWorker.KEY_MANUAL, false))
        val infos = TestWorkManager.infos(context, workName)
        assertTrue(
            "the fallback is gone, so the slot cannot fire twice",
            infos.none { it.id == fallback.id && !it.state.isFinished },
        )
        assertTrue(infos.none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `the alarm leaves a fire that is already running alone`() = runBlocking {
        armOnceJob()
        TestWorkManager.runPending(context, workName)
        val running = TestWorkManager.infos(context, workName).single()
        assertEquals("precondition: WorkManager woke first", WorkInfo.State.RUNNING, running.state)

        scheduler.triggerNaturalFireNow("once1")

        val infos = TestWorkManager.infos(context, workName)
        assertEquals(listOf(running.id to WorkInfo.State.RUNNING), infos.map { it.id to it.state })
        assertEquals("nothing started a second time", 1, TestWorkManager.started.size)
    }
}
