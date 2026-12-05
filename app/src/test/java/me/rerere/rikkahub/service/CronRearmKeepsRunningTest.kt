package me.rerere.rikkahub.service

import android.app.AlarmManager
import android.app.Application
import android.content.Context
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/**
 * Boot, a clock or timezone change, and resuming after a pause re-arm every enabled job. That
 * re-arm enqueued with REPLACE, which cancels a fire that is running at that moment; the cancel
 * path then consumed the slot, and a once job ended up disabled without ever having run.
 * Real WorkManager here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronRearmKeepsRunningTest {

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
        name = "digest",
        prompt = "summarise",
        assistantId = "a",
        scheduleType = "cron",
        cronExpression = "0 9 * * *",
        createdAtMs = 1L,
    )

    private fun states(id: String) = TestWorkManager.infos(context, "cron_job_$id").map { it.id to it.state }

    @Test
    fun `re-arming every job leaves a running fire alone`() = runBlocking {
        val job = cronJob("j1")
        repo.upsert(job)
        scheduler.schedule(job)
        TestWorkManager.runPending(context, "cron_job_j1")
        val running = states("j1")
        assertEquals(WorkInfo.State.RUNNING, running.single().second)

        scheduler.rearmAllEnabled()
        scheduler.schedule(job, replaceRunning = false)

        assertEquals("the running fire survives; its own tail re-arms it", running, states("j1"))
    }

    @Test
    fun `re-arming still replaces a fire that is only waiting`() = runBlocking {
        val job = cronJob("j2")
        repo.upsert(job)
        scheduler.schedule(job)
        val waiting = TestWorkManager.infos(context, "cron_job_j2").single()

        scheduler.rearmAllEnabled()

        val infos = TestWorkManager.infos(context, "cron_job_j2")
        assertTrue(infos.none { it.id == waiting.id && !it.state.isFinished })
        assertNotEquals(waiting.id, infos.single { it.state == WorkInfo.State.ENQUEUED }.id)
    }

    @Test
    fun `re-arming restores a one-time job's exact alarm`() = runBlocking {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        val at = System.currentTimeMillis() + 60 * 60_000L
        repo.upsert(cronJob("j3").copy(scheduleType = "once", cronExpression = null, atUnixMs = at))

        scheduler.rearmAllEnabled()

        val alarms = shadowOf(context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).scheduledAlarms
        assertEquals(listOf(at), alarms.map { it.triggerAtMs })
    }
}
