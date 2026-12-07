package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import androidx.work.WorkInfo
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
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

    private suspend fun armOnceJob(atMs: Long = System.currentTimeMillis() + 60 * 60_000L): ScheduledJobEntity {
        val job = ScheduledJobEntity(
            id = "once1",
            name = "reminder",
            prompt = "remind me",
            assistantId = "a",
            scheduleType = "once",
            atUnixMs = atMs,
            createdAtMs = 1L,
        )
        repo.upsert(job)
        scheduler.schedule(job)
        return job
    }

    /** The alarm rings at the job's moment: the row's next run has just been reached. */
    private suspend fun armDueOnceJob(): ScheduledJobEntity = armOnceJob(atMs = System.currentTimeMillis() - 1_000L)

    private fun states() = TestWorkManager.infos(context, workName).map { it.id to it.state }

    @Test
    fun `the alarm runs a waiting job now, exactly once`() = runBlocking {
        TestWorkManager.park = false
        armDueOnceJob()
        val fallback = TestWorkManager.infos(context, workName).single()
        assertEquals("precondition: the fallback has not started", WorkInfo.State.ENQUEUED, fallback.state)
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

    @Test
    fun `a late alarm whose slot already ran leaves the next slot waiting`() = runBlocking {
        TestWorkManager.park = false
        // WorkManager ran the alarm's slot first and re-armed: the row points at the next slot.
        val job = ScheduledJobEntity(
            id = "daily1",
            name = "morning brief",
            prompt = "brief me",
            assistantId = "a",
            scheduleType = "cron",
            cronExpression = "0 9 * * *",
            startAtUnixMs = System.currentTimeMillis() + 2 * 60 * 60_000L,
            createdAtMs = 1L,
        )
        repo.upsert(job)
        scheduler.schedule(job)
        val next = TestWorkManager.infos(context, "cron_job_daily1").single()

        scheduler.triggerNaturalFireNow("daily1")
        TestWorkManager.networkUp(context, "cron_job_daily1")

        assertEquals(
            "the next slot's request is untouched",
            listOf(next.id to WorkInfo.State.ENQUEUED),
            TestWorkManager.infos(context, "cron_job_daily1").map { it.id to it.state },
        )
        assertTrue("nothing ran early", TestWorkManager.started.isEmpty())
    }

    @Test
    fun `the alarm replaces nothing while the fire gate is held`() = runBlocking {
        armDueOnceJob()
        val fallback = TestWorkManager.infos(context, workName).single()

        cronFireGate.lock()
        val alarm = try {
            launch(start = CoroutineStart.UNDISPATCHED) { scheduler.triggerNaturalFireNow("once1") }.also {
                assertTrue("the alarm waits for the gate", it.isActive)
                assertEquals("nothing replaced yet", listOf(fallback.id to WorkInfo.State.ENQUEUED), states())
            }
        } finally {
            cronFireGate.unlock()
        }
        alarm.join()

        val infos = TestWorkManager.infos(context, workName)
        assertTrue("then the alarm's request replaces the fallback", infos.none { it.id == fallback.id && !it.state.isFinished })
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun `a re-arm that spares running fires also waits for the fire gate`() = runBlocking {
        val job = armOnceJob()
        val waiting = TestWorkManager.infos(context, workName).single()

        cronFireGate.lock()
        val rearm = try {
            launch(start = CoroutineStart.UNDISPATCHED) { scheduler.schedule(job, replaceRunning = false) }.also {
                assertTrue("the re-arm waits for the gate", it.isActive)
                assertEquals("nothing replaced yet", listOf(waiting.id to WorkInfo.State.ENQUEUED), states())
            }
        } finally {
            cronFireGate.unlock()
        }
        rearm.join()

        val infos = TestWorkManager.infos(context, workName)
        assertTrue("then the waiting request is replaced", infos.none { it.id == waiting.id && !it.state.isFinished })
        assertEquals(1, infos.count { it.state == WorkInfo.State.ENQUEUED })
    }
}
