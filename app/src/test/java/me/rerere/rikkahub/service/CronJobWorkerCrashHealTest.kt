package me.rerere.rikkahub.service

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import androidx.work.WorkInfo
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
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
import org.junit.Assert.assertNotNull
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

/**
 * The real [CronJobWorker] when something breaks in the middle of a run, after its run row and
 * ledger row are open. No conversation store is registered, so the model run throws the moment
 * it opens the job's chat. The worker must close both rows as failed, re-arm the job, free it
 * for the next fire and still hand the failure to WorkManager.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronJobWorkerCrashHealTest {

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

    @Test
    fun `a fire that breaks mid-run closes its rows as failed and re-arms the job`() = runBlocking {
        db.scheduledJobDao().upsert(
            ScheduledJobEntity(
                id = "job1",
                name = "Dana's digest",
                prompt = "summarise the news",
                assistantId = "0b7e6c2a-4f1d-4e8a-9c3b-5d2e1f6a7b8c",
                scheduleType = "cron",
                cronExpression = "0 9 * * *",
                createdAtMs = 1L,
                nextRunAtMs = System.currentTimeMillis() - 1_000L,
            ),
        )
        val before = System.currentTimeMillis()

        val failure = try {
            TestListenableWorkerBuilder<CronJobWorker>(context)
                .setInputData(workDataOf(CronJobWorker.KEY_JOB_ID to "job1"))
                .build()
                .doWork()
            null
        } catch (e: Exception) {
            e
        }

        assertNotNull("the failure still reaches WorkManager", failure)
        val row = db.scheduledJobRunDao().getMostRecent("job1")!!
        assertEquals("the optimistic row is closed as failed", "failed", row.outcome)
        assertNotNull("and finished", row.finishedAtMs)
        assertTrue(row.errorMessage.orEmpty(), row.errorMessage.orEmpty().startsWith("worker crashed: "))
        val ledger = db.agentRunDao().getRecent(10).single()
        assertEquals(AgentRunStatus.failed.name, ledger.status)
        assertEquals("worker crashed", ledger.lastError)
        assertNotNull(ledger.finishedAtMs)
        assertTrue("the next slot is armed", db.scheduledJobDao().getById("job1")!!.nextRunAtMs!! > before)
        assertTrue(
            "WorkManager holds the next fire",
            TestWorkManager.infos(context, "cron_job_job1").any { it.state == WorkInfo.State.ENQUEUED },
        )
        assertTrue("the job is free for the next fire", CronJobRunningTracker.start("job1"))
        CronJobRunningTracker.stop("job1")
    }
}
