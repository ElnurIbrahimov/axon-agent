package me.rerere.rikkahub.service

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.room.Room
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

/**
 * The real [CronJobWorker] against an in-memory database, real settings and a real WorkManager.
 * The job's assistant id is not a UUID, so a fire that gets as far as the model records
 * `failed: bad_assistant_id`; any other outcome means a gate stopped it before the model ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronFireGatesTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    @Volatile private var prefs: Preferences = emptyPreferences()

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(prefs) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(prefs).also { prefs = it }
    }

    @Before
    fun setUp() {
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        startKoin {
            modules(module {
                single { PebbleEngine.Builder().build() }
                single { SettingsStore(context, scope, dataStore) }
                single { ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao()) }
                single { ScheduledJobRunRepository(db.scheduledJobRunDao()) }
                single { WorkflowRepository(db.workflowDao(), db.workflowRunDao()) }
                single { AgentRunRepository(db.agentRunDao()) }
                single<CronApprovalDao> { db.cronApprovalDao() }
                single {
                    CronJobScheduler(
                        context,
                        get(),
                        pauseUntilProvider = { get<SettingsStore>().settingsFlowRaw.first().automationsPausedUntilMs },
                    )
                }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
        TestWorkManager.shutdown(context)
    }

    private suspend fun insertJob(id: String = "job1") {
        db.scheduledJobDao().upsert(
            ScheduledJobEntity(
                id = id,
                name = "digest",
                prompt = "summarise the news",
                assistantId = "not-a-uuid",
                scheduleType = "cron",
                cronExpression = "0 9 * * *",
                createdAtMs = 1L,
                nextRunAtMs = System.currentTimeMillis() - 1_000L,
            ),
        )
    }

    private suspend fun fire(jobId: String, manual: Boolean): ListenableWorker.Result =
        TestListenableWorkerBuilder<CronJobWorker>(context)
            .setInputData(workDataOf(CronJobWorker.KEY_JOB_ID to jobId, CronJobWorker.KEY_MANUAL to manual))
            .build()
            .doWork()

    private suspend fun outcomes(jobId: String) =
        db.scheduledJobRunDao().getRecent(jobId, 200).sortedBy { it.startedAtMs }.map { it.outcome }

    private fun states(jobId: String) = TestWorkManager.infos(context, "cron_job_$jobId").map { it.id to it.state }

    @Test
    fun `a retry or a spent catch-up that loses to the running natural fire leaves it running`() = runBlocking {
        insertJob()
        CronJobScheduler(context, ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao()))
            .schedule(db.scheduledJobDao().getById("job1")!!)
        TestWorkManager.runPending(context, "cron_job_job1")
        val running = states("job1")
        assertEquals("precondition: the natural fire is running", WorkInfo.State.RUNNING, running.single().second)

        // The natural fire's worker holds the job while it generates.
        assertTrue(CronJobRunningTracker.start("job1"))
        try {
            TestListenableWorkerBuilder<CronJobWorker>(context)
                .setInputData(
                    workDataOf(
                        CronJobWorker.KEY_JOB_ID to "job1",
                        CronJobWorker.KEY_RETRY_SLOT to System.currentTimeMillis() - 15 * 60_000L,
                    ),
                )
                .build()
                .doWork()
            TestListenableWorkerBuilder<CronJobWorker>(context)
                .setInputData(workDataOf(CronJobWorker.KEY_JOB_ID to "job1", CronJobWorker.KEY_CATCHUP to true))
                // Its waits for the running twin are used up.
                .setRunAttemptCount(10)
                .build()
                .doWork()
        } finally {
            CronJobRunningTracker.stop("job1")
        }

        assertEquals(listOf("concurrent_skip", "concurrent_skip"), outcomes("job1"))
        assertEquals("the natural fire was neither replaced nor cancelled", running, states("job1"))
    }

    @Test
    fun `a natural fire that loses to a running manual one still re-arms the job`() = runBlocking {
        insertJob()

        // A manual run holds the job.
        assertTrue(CronJobRunningTracker.start("job1"))
        try {
            fire("job1", manual = false)
        } finally {
            CronJobRunningTracker.stop("job1")
        }

        assertEquals(listOf("concurrent_skip"), outcomes("job1"))
        val now = System.currentTimeMillis()
        assertTrue("the next slot is armed", db.scheduledJobDao().getById("job1")!!.nextRunAtMs!! > now)
        val armed = TestWorkManager.infos(context, "cron_job_job1").single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue(armed.nextScheduleTimeMillis > now)
    }

    @Test
    fun `a fire stopped while it waits at the fire gate leaves no trace`() = runBlocking {
        insertJob()
        val before = db.scheduledJobDao().getById("job1")
        val worker = TestListenableWorkerBuilder<CronJobWorker>(context)
            .setInputData(workDataOf(CronJobWorker.KEY_JOB_ID to "job1", CronJobWorker.KEY_MANUAL to false))
            .build()

        // The exact alarm is deciding to replace this fire's request.
        cronFireGate.lock()
        try {
            val waiting = launch(start = CoroutineStart.UNDISPATCHED) { worker.doWork() }
            assertTrue("the fire waits at the gate", waiting.isActive)
            // The replace stops it.
            waiting.cancelAndJoin()
        } finally {
            cronFireGate.unlock()
        }

        assertEquals("no run row", emptyList<String>(), outcomes("job1"))
        assertEquals("nothing re-armed over the alarm's request", emptyList<Any>(), states("job1"))
        assertEquals("the job row is untouched", before, db.scheduledJobDao().getById("job1"))

        fire("job1", manual = false)
        assertEquals("the gate is open again", listOf("failed"), outcomes("job1"))
    }

    @Test
    fun `a natural fire during a pause is skipped and pushed past the pause`() = runBlocking {
        val pausedUntil = System.currentTimeMillis() + 2 * 60 * 60_000L
        prefs = preferencesOf(longPreferencesKey("automations_paused_until_ms") to pausedUntil)
        insertJob()

        fire("job1", manual = false)

        assertEquals("recorded, and the model never ran", listOf("skipped_paused"), outcomes("job1"))
        val armed = TestWorkManager.infos(context, "cron_job_job1").single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue("the next fire waits for the pause to end", armed.nextScheduleTimeMillis >= pausedUntil - 5_000L)
    }

    @Test
    fun `a manual fire during a pause still runs`() = runBlocking {
        prefs = preferencesOf(
            longPreferencesKey("automations_paused_until_ms") to System.currentTimeMillis() + 60 * 60_000L,
        )
        insertJob()

        fire("job1", manual = true)

        assertEquals(listOf("failed"), outcomes("job1"))
        assertTrue(db.scheduledJobRunDao().getMostRecent("job1")!!.errorMessage!!.startsWith("bad_assistant_id"))
    }

    @Test
    fun `a natural fire inside quiet hours is skipped`() = runBlocking {
        val hour = ZonedDateTime.now().hour
        prefs = preferencesOf(
            intPreferencesKey("automation_quiet_start_hour") to hour,
            intPreferencesKey("automation_quiet_end_hour") to (hour + 1) % 24,
        )
        insertJob()

        fire("job1", manual = false)

        assertEquals(listOf("skipped_quiet"), outcomes("job1"))
    }

    @Test
    fun `without a pause the natural fire runs`() = runBlocking {
        insertJob()

        fire("job1", manual = false)

        assertEquals(listOf("failed"), outcomes("job1"))
    }

    @Test
    fun `the global daily cap skips the 101st background run but never a manual one`() = runBlocking {
        val today = dailyCapStartMs(System.currentTimeMillis())
        val runs = db.scheduledJobRunDao()
        repeat(59) { runs.insert(run("other", "success", today)) }
        // Skips and suppressed duplicates never ran, and yesterday is over: none of these count.
        listOf("concurrent_skip", "skipped_paused", "skipped_cap", "skipped_daily_cap", "process_killed_replay")
            .forEach { runs.insert(run("other", it, today)) }
        repeat(5) { runs.insert(run("other", "success", today - 60_000L)) }
        repeat(40) {
            db.workflowRunDao().insert(WorkflowRunEntity(workflowId = "wf", firedAtMs = today, status = "SUCCESS", durationMs = 1L))
        }
        db.workflowRunDao().insert(WorkflowRunEntity(workflowId = "wf", firedAtMs = today, status = "SKIPPED_COOLDOWN", durationMs = 0L))
        insertJob()

        fire("job1", manual = false)
        assertEquals("the 100th run of the day still goes ahead", listOf("failed"), outcomes("job1"))

        fire("job1", manual = false)
        assertEquals(listOf("failed", "skipped_cap"), outcomes("job1"))

        fire("job1", manual = true)
        assertEquals("a manual run is never capped", listOf("failed", "failed", "skipped_cap"), outcomes("job1").sorted())
    }

    @Test
    fun `skip rows never push the last real run out of history`() = runBlocking {
        // A noisy trigger in cooldown writes a SKIPPED row per event; with the plain
        // newest-100 trim the one real run fell out and the cooldown read "never ran".
        val workflows = WorkflowRepository(db.workflowDao(), db.workflowRunDao())
        workflows.recordFire("wf", firedAtMs = 1L, status = me.rerere.rikkahub.workflow.model.WorkflowRunStatus.SUCCESS, durationMs = 1L, errorMessage = null)
        for (at in 2L..151L) {
            workflows.recordFire("wf", firedAtMs = at, status = me.rerere.rikkahub.workflow.model.WorkflowRunStatus.SKIPPED_COOLDOWN, durationMs = 0L, errorMessage = null)
        }

        assertEquals(1L, workflows.lastActualFireAtMs("wf"))
        val kept = workflows.lastRuns("wf", limit = 200)
        assertEquals("the newest 100 rows, plus the real run beyond them", 101, kept.size)
    }

    @Test
    fun `a daily cap of zero means no cap`() = runBlocking {
        prefs = preferencesOf(intPreferencesKey("headless_max_runs_per_day") to 0)
        val today = dailyCapStartMs(System.currentTimeMillis())
        repeat(150) { db.scheduledJobRunDao().insert(run("other", "success", today)) }
        insertJob()

        fire("job1", manual = false)

        assertEquals(listOf("failed"), outcomes("job1"))
    }

    @Test
    fun `a one-time job hit by the global cap waits for midnight instead of being used up`() = runBlocking {
        val now = System.currentTimeMillis()
        repeat(100) { db.scheduledJobRunDao().insert(run("other", "success", dailyCapStartMs(now))) }
        insertOnceJob(atMs = now - 1_000L)

        fire("job1", manual = false)

        assertEquals(listOf("skipped_cap"), outcomes("job1"))
        assertWaitsForTomorrow(now)
    }

    @Test
    fun `a one-time job over its own daily cap also waits for midnight`() = runBlocking {
        val now = System.currentTimeMillis()
        // A manual run earlier today already used the job's one run a day.
        db.scheduledJobRunDao().insert(run("job1", "success", dailyCapStartMs(now)))
        insertOnceJob(atMs = now - 1_000L, maxRunsPerDay = 1)

        fire("job1", manual = false)

        assertEquals(listOf("success", "skipped_daily_cap"), outcomes("job1"))
        assertWaitsForTomorrow(now)
    }

    private suspend fun insertOnceJob(atMs: Long, maxRunsPerDay: Int? = null) {
        db.scheduledJobDao().upsert(
            ScheduledJobEntity(
                id = "job1",
                name = "call the bank",
                prompt = "remind me to call the bank",
                assistantId = "not-a-uuid",
                scheduleType = "once",
                atUnixMs = atMs,
                createdAtMs = 1L,
                nextRunAtMs = atMs,
                maxRunsPerDay = maxRunsPerDay,
            ),
        )
    }

    private suspend fun assertWaitsForTomorrow(nowMs: Long) {
        val midnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val job = db.scheduledJobDao().getById("job1")!!
        assertTrue("the reminder stays on", job.enabled)
        assertNull("it never ran", job.lastRunAtMs)
        val next = job.nextRunAtMs!!
        assertTrue("next run $next is after midnight $midnight", next > midnight)
        assertTrue("and shortly after it", next <= midnight + 15 * 60_000L)
        assertTrue("the skipped slot was in the past", next > nowMs)
        val armed = TestWorkManager.infos(context, "cron_job_job1").single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue("WorkManager waits for it too", armed.nextScheduleTimeMillis >= midnight - 5_000L)
    }

    private fun run(jobId: String, outcome: String, startedAtMs: Long) = ScheduledJobRunEntity(
        id = UUID.randomUUID().toString(),
        jobId = jobId,
        mode = "llm",
        scheduledAtMs = startedAtMs,
        startedAtMs = startedAtMs,
        finishedAtMs = startedAtMs,
        outcome = outcome,
        conversationId = null,
        errorMessage = null,
    )
}
