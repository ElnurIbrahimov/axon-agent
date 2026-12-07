package me.rerere.rikkahub.workflow.trigger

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
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.execution.WorkflowActionRunner
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.junit.After
import org.junit.Assert.assertEquals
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
 * "When the phone starts" workflows used to reach the engine only through the trigger
 * registry's boot family. When the registry had not bound it yet (a slow or failed start), the
 * boot did nothing, with nothing in the log or the history. The dispatch now reads the
 * workflows itself: here the registry is never created at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BootDispatchTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: WorkflowRepository
    private val ran = java.util.Collections.synchronizedList(mutableListOf<String>())

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { emit(emptyPreferences()) }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(emptyPreferences())
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = WorkflowRepository(db.workflowDao(), db.workflowRunDao())
        val engine = WorkflowEngine(
            repo,
            SettingsStore(context, scope, dataStore),
            ContextProvider(context),
            WorkflowActionRunner(),
            toolSurface = { def ->
                listOf(
                    Tool(
                        name = "get_weather",
                        description = "fake",
                        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                        execute = { ran += def.id; listOf(UIMessagePart.Text("sunny")) },
                    ),
                )
            },
        )
        startKoin {
            modules(module {
                single<Context> { context }
                single { PebbleEngine.Builder().build() }
                single { AgentRunRepository(db.agentRunDao()) }
                single { ScheduledJobRunRepository(db.scheduledJobRunDao()) }
                single { me.rerere.ai.provider.ProviderManager(okhttp3.OkHttpClient(), context) }
                single { repo }
                single { engine }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
    }

    private fun workflow(id: String, trigger: TriggerSpec) = WorkflowDefinition(
        id = id,
        name = id,
        trigger = trigger,
        actions = listOf(WorkflowAction(tool = "get_weather", args = JsonObject(emptyMap()))),
    )

    @Test
    fun `a phone start runs the boot workflows without the trigger registry`() = runBlocking {
        repo.upsert(workflow("on-boot", TriggerSpec.BootCompleted))
        repo.upsert(workflow("by-hand", TriggerSpec.Manual))
        repo.upsert(workflow("boot-but-off", TriggerSpec.BootCompleted))
        repo.setEnabled("boot-but-off", false)

        WorkflowBootDispatcher.fireBootWorkflows()

        assertEquals("only the enabled boot workflow ran", listOf("on-boot"), ran.toList())
        assertEquals(listOf(WorkflowRunStatus.SUCCESS), repo.lastRuns("on-boot").map { it.status })
        assertEquals(emptyList<WorkflowRunStatus>(), repo.lastRuns("by-hand").map { it.status })
        assertEquals(emptyList<WorkflowRunStatus>(), repo.lastRuns("boot-but-off").map { it.status })
    }
}
