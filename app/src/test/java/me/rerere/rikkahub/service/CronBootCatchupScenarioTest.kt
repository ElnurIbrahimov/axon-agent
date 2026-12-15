package me.rerere.rikkahub.service

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import io.pebbletemplates.pebble.PebbleEngine
import java.time.Duration
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.brief.DailyBriefJob
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.CronApprovalDao
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowSystemClock

/**
 * Reboot with an overdue scheduled job. The phone was off over the job's slot; at boot WorkManager
 * re-dispatches the persisted request for that slot while the boot receiver plans the catch-up for
 * the same slot. Real WorkManager (test driver), real database, the real boot catch-up and the real
 * [CronJobWorker]. The job's assistant id is not a UUID, so a fire that reaches the model records
 * `failed: bad_assistant_id`: every such row is one model run.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronBootCatchupScenarioTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: ScheduledJobRepository
    private lateinit var runRepo: ScheduledJobRunRepository
    @Volatile private var prefs: Preferences = emptyPreferences()

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(prefs) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(prefs).also { prefs = it }
    }

    /** The slot the phone was off for: an hour ago, on the minute. */
    private val slotTime: ZonedDateTime = ZonedDateTime.now().minusHours(1).withSecond(0).withNano(0)
    private val slot = slotTime.toInstant().toEpochMilli()
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        bootRestoreGate.complete(Unit)
        TestWorkManager.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
        runRepo = ScheduledJobRunRepository(db.scheduledJobRunDao())
        startKoin {
            modules(module {
                single { PebbleEngine.Builder().build() }
                single { SettingsStore(context, scope, dataStore) }
                single { repo }
                single { runRepo }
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
        // This process just started, as it does after a reboot.
        processStartMsForTest = System.currentTimeMillis()
    }

    @After
    fun tearDown() {
        processStartMsForTest = null
        stopKoin()
        scope.cancel()
        db.close()
        TestWorkManager.shutdown(context)
    }

    private val scheduler get() = org.koin.core.context.GlobalContext.get().get<CronJobScheduler>()

    private fun dailyBrief(): ScheduledJobEntity =
        DailyBriefJob.build(
            assistantId = "not-a-uuid",
            hour = slotTime.hour,
            minute = slotTime.minute,
            city = null,
            nowMs = slot - 2 * day,
            name = "Daily brief",
        ).copy(lastRunAtMs = slot - day, nextRunAtMs = slot)

    /** WorkManager's own record of the slot's request, armed before the phone went off, now overdue and started. */
    private fun naturalRequestStarted(jobId: String) {
        val request = OneTimeWorkRequestBuilder<CronJobWorker>()
            .setInitialDelay(1, TimeUnit.HOURS)
            .setConstraints(catchupConstraints("llm"))
            .setInputData(Data.Builder().putString(CronJobWorker.KEY_JOB_ID, jobId).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("cron_job_$jobId", ExistingWorkPolicy.REPLACE, request).result.get()
        TestWorkManager.runPending(context, "cron_job_$jobId")
        assertEquals(WorkInfo.State.RUNNING, TestWorkManager.infos(context, "cron_job_$jobId").single().state)
    }

    private suspend fun naturalFire(jobId: String): ListenableWorker.Result =
        TestListenableWorkerBuilder<CronJobWorker>(context)
            .setInputData(Data.Builder().putString(CronJobWorker.KEY_JOB_ID, jobId).build())
            .build()
            .doWork()

    private suspend fun rows(jobId: String) = db.scheduledJobRunDao().getRecent(jobId, 200).sortedBy { it.startedAtMs }

    private suspend fun modelRuns(jobId: String) = rows(jobId).count { it.errorMessage?.startsWith("bad_assistant_id") == true }

    private suspend fun boot() = BootCatchup(repo, runRepo, scheduler).applyCatchupAndSchedule(context)

    @Test
    fun `reboot with an overdue Daily brief, its own fire started first - one record, no late brief`() = runBlocking {
        repo.upsert(dailyBrief())
        naturalRequestStarted(DailyBriefJob.JOB_ID)

        boot()
        naturalFire(DailyBriefJob.JOB_ID)

        assertEquals("the brief is not sent late", 0, modelRuns(DailyBriefJob.JOB_ID))
        assertEquals("one record of the missed slot", listOf("skipped_catchup"), rows(DailyBriefJob.JOB_ID).map { it.outcome })
        val job = repo.getById(DailyBriefJob.JOB_ID)!!
        assertTrue("tomorrow's brief is armed", job.nextRunAtMs!! > System.currentTimeMillis())
        assertTrue(
            "and its request waits for it",
            TestWorkManager.infos(context, "cron_job_${DailyBriefJob.JOB_ID}").any { it.state == WorkInfo.State.ENQUEUED },
        )
    }

    @Test
    fun `reboot with an overdue Daily brief, the boot receiver late - still one record`() = runBlocking {
        repo.upsert(dailyBrief())
        naturalRequestStarted(DailyBriefJob.JOB_ID)

        naturalFire(DailyBriefJob.JOB_ID)
        boot()

        assertEquals(0, modelRuns(DailyBriefJob.JOB_ID))
        assertEquals(listOf("skipped_catchup"), rows(DailyBriefJob.JOB_ID).map { it.outcome })
        assertEquals(slot, rows(DailyBriefJob.JOB_ID).single().scheduledAtMs)
    }

    @Test
    fun `reboot with an overdue fire-once job whose run outlasts the replay window - exactly one run`() = runBlocking {
        val job = dailyBrief().copy(id = "digest", name = "Digest", catchup = "fire_once", tags = null)
        repo.upsert(job)
        naturalRequestStarted("digest")

        boot()
        // The natural fire runs the slot (the catch-up waits for it)...
        naturalFire("digest")
        assertEquals(1, modelRuns("digest"))
        // ...and took 20 minutes, as briefs and research runs do.
        val ran = rows("digest").single { it.errorMessage?.startsWith("bad_assistant_id") == true }
        db.scheduledJobRunDao().update(ran.copy(startedAtMs = System.currentTimeMillis() - 20 * 60_000L))

        // Then the catch-up the boot receiver enqueued for the same slot gets its turn.
        // It waits for the network (an LLM job): the network is up, so WorkManager starts it.
        TestWorkManager.networkUp(context, "cron_job_digest_catchup_0")
        val catchupInput = TestWorkManager.started.last { it.getBoolean(CronJobWorker.KEY_CATCHUP, false) }
        assertEquals(slot, catchupInput.getLong(CronJobWorker.KEY_CATCHUP_SLOT, 0L))
        TestListenableWorkerBuilder<CronJobWorker>(context).setInputData(catchupInput).build().doWork()

        assertEquals("the slot ran once", 1, modelRuns("digest"))
        assertTrue(rows("digest").any { it.outcome == "process_killed_replay" && it.scheduledAtMs == slot })
    }

    @Test
    fun `a slot that ran late while the phone was on is not skipped`() = runBlocking {
        // The phone booted three hours ago; Doze held the brief back and the process came up late.
        ShadowSystemClock.advanceBy(Duration.ofHours(3))
        repo.upsert(dailyBrief())

        naturalFire(DailyBriefJob.JOB_ID)

        assertEquals("the late brief still goes out", 1, modelRuns(DailyBriefJob.JOB_ID))
    }

    @Test
    fun `a natural fire whose slot already ran is suppressed and the job re-armed`() = runBlocking {
        val job = dailyBrief().copy(id = "j2", catchup = "fire_once", tags = null)
        repo.upsert(job)
        // Long-running phone: the slot is not one the phone was off for.
        ShadowSystemClock.advanceBy(Duration.ofHours(3))
        naturalFire("j2")
        assertEquals(1, modelRuns("j2"))
        // WorkManager replays the same request hours later (a killed process, Doze).
        repo.upsert(repo.getById("j2")!!.copy(nextRunAtMs = slot))

        naturalFire("j2")

        assertEquals("not run twice", 1, modelRuns("j2"))
        assertTrue(rows("j2").any { it.outcome == "process_killed_replay" })
        assertTrue("re-armed past the slot", repo.getById("j2")!!.nextRunAtMs!! > System.currentTimeMillis())
    }

    @Test
    fun `a row that used no slot, written after the slot ran, does not hide its run`() = runBlocking {
        val job = dailyBrief().copy(id = "j3", catchup = "fire_once", tags = null)
        repo.upsert(job)
        // Long-running phone: the slot is not one the phone was off for.
        ShadowSystemClock.advanceBy(Duration.ofHours(3))
        naturalFire("j3")
        assertEquals(1, modelRuns("j3"))
        // Then a skip row for the same slot lands after it (a boot catch-up's record of the slot).
        val now = System.currentTimeMillis()
        db.scheduledJobRunDao().insert(
            me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity(
                id = "skip-after", jobId = "j3", mode = "llm", scheduledAtMs = slot,
                startedAtMs = now + 60_000L, finishedAtMs = now + 60_000L, outcome = "skipped_catchup",
            ),
        )
        // WorkManager replays the same request: the slot's real run still suppresses it.
        repo.upsert(repo.getById("j3")!!.copy(nextRunAtMs = slot))

        naturalFire("j3")

        assertEquals("not run twice", 1, modelRuns("j3"))
    }
}
