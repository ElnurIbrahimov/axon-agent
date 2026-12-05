package me.rerere.rikkahub.workflow.execution

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.service.dailyCapStartMs
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * The global daily cap on background runs is shared by scheduled jobs and workflows: a trigger
 * fire over the cap is recorded as skipped, a run the user asks for still goes ahead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowGlobalCapTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: WorkflowRepository
    private lateinit var engine: WorkflowEngine

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(emptyPreferences()) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(emptyPreferences())
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = WorkflowRepository(db.workflowDao(), db.workflowRunDao())
        startKoin {
            modules(module {
                single<Context> { context }
                single { PebbleEngine.Builder().build() }
                single { AgentRunRepository(db.agentRunDao()) }
                single { ScheduledJobRunRepository(db.scheduledJobRunDao()) }
            })
        }
        val settings = SettingsStore(context, scope, dataStore)
        engine = WorkflowEngine(repo, settings, ContextProvider(context), WorkflowActionRunner())
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
    }

    @Test
    fun `a trigger fire over the cap is skipped, a manual run is not`() = runBlocking {
        val today = dailyCapStartMs(System.currentTimeMillis())
        repeat(100) {
            db.scheduledJobRunDao().insert(
                ScheduledJobRunEntity(
                    id = UUID.randomUUID().toString(), jobId = "job", mode = "llm",
                    scheduledAtMs = today, startedAtMs = today, finishedAtMs = today,
                    outcome = "success", conversationId = null, errorMessage = null,
                ),
            )
        }
        repo.upsert(
            WorkflowDefinition(
                id = "wf1",
                name = "test",
                trigger = TriggerSpec.Manual,
                actions = listOf(WorkflowAction(tool = "noop", args = JsonObject(emptyMap()))),
            ),
        )

        val triggered = engine.fire("wf1")
        assertEquals(WorkflowRunStatus.SKIPPED_DAILY_CAP, triggered.status)

        val manual = engine.fire("wf1", manual = true)
        assertNotEquals("the user's own run is never capped", WorkflowRunStatus.SKIPPED_DAILY_CAP, manual.status)
    }
}
