package me.rerere.rikkahub.workflow.trigger

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.room.Room
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.execution.WorkflowActionRunner
import me.rerere.rikkahub.workflow.execution.WorkflowEngine
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

/**
 * The watcher saved the new page before it knew what became of the change: when the judge could
 * not answer, or the fire was held back by a pause or quiet hours, the change was already
 * recorded as seen and was never reported.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebWatchWorkerTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: WorkflowRepository

    @Volatile private var page = "<p>a</p>"
    @Volatile private var pageCode = 200
    private val pausedUntil = MutableStateFlow(0L)

    /** The watched page answers with [page] and [pageCode]; anything else (a model call) fails. */
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (code, body) = if (request.url.host == "watch.test") pageCode to page else 500 to "unavailable"
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()

    private val dataStore = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = kotlinx.coroutines.flow.flow {
            pausedUntil.collect { emit(mutablePreferencesOf(longPreferencesKey("automations_paused_until_ms") to it)) }
        }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(mutablePreferencesOf())
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = WorkflowRepository(db.workflowDao(), db.workflowRunDao())
        val settings = SettingsStore(context, scope, dataStore)
        val providers = ProviderManager(client, context)
        startKoin {
            modules(module {
                single<Context> { context }
                single { PebbleEngine.Builder().build() }
                single { AgentRunRepository(db.agentRunDao()) }
                single { ScheduledJobRunRepository(db.scheduledJobRunDao()) }
                single { repo }
                single { settings }
                single { providers }
                single { client }
                single { WorkflowEngine(repo, settings, ContextProvider(context), WorkflowActionRunner(), toolSurface = { emptyList() }) }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
    }

    private suspend fun watch(id: String, instruction: String) = repo.upsert(
        WorkflowDefinition(
            id = id,
            name = id,
            trigger = TriggerSpec.WebWatch(url = "https://watch.test/page", instruction = instruction),
            actions = listOf(WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 0.5) })),
        ),
    )

    private suspend fun check(id: String) {
        TestListenableWorkerBuilder<WorkflowWebWatchWorker>(context)
            .setInputData(workDataOf(WebWatchTriggerFamily.KEY_WORKFLOW_ID to id))
            .build()
            .doWork()
    }

    @Test
    fun `a change the judge could not weigh is still new at the next check`() = runBlocking {
        watch("w1", instruction = "tell me when a price drops")
        check("w1")
        page = "<p>a</p><p>b</p>"

        check("w1")

        assertEquals("the page is not marked seen", "a", WebWatchStore(context).text("w1"))
    }

    @Test
    fun `a change held back by a pause is delivered after it`() = runBlocking {
        watch("w2", instruction = "")
        check("w2")
        page = "<p>a</p><p>b</p>"
        pausedUntil.value = System.currentTimeMillis() + 60 * 60_000L

        check("w2")
        pausedUntil.value = 0L
        check("w2")

        assertEquals(
            listOf(WorkflowRunStatus.SUCCESS, WorkflowRunStatus.SKIPPED_PAUSED),
            repo.lastRuns("w2").map { it.status },
        )
    }

    @Test
    fun `a page that keeps failing is reported once as a failed run`() = runBlocking {
        watch("w3", instruction = "")
        check("w3")
        pageCode = 403

        repeat(WATCH_FAILURE_REPORT_AT + 2) { check("w3") }

        val runs = repo.lastRuns("w3")
        assertEquals(listOf(WorkflowRunStatus.FAILED), runs.map { it.status })
        val error = runs.single().errorMessage.orEmpty()
        assertTrue(error, error.contains("HTTP 403"))
    }

    @Test
    fun `a check that works starts the failure count again`() = runBlocking {
        watch("w4", instruction = "")
        check("w4")
        pageCode = 500
        repeat(WATCH_FAILURE_REPORT_AT - 1) { check("w4") }
        pageCode = 200
        check("w4")
        pageCode = 500
        repeat(WATCH_FAILURE_REPORT_AT - 1) { check("w4") }

        assertTrue(repo.lastRuns("w4").isEmpty())
    }

    @Test
    fun `a change no model can weigh is reported as a failed run`() = runBlocking {
        watch("w5", instruction = "tell me when a price drops")
        check("w5")
        page = "<p>a</p><p>b</p>"

        repeat(WATCH_FAILURE_REPORT_AT) { check("w5") }

        val runs = repo.lastRuns("w5")
        assertEquals(listOf(WorkflowRunStatus.FAILED), runs.map { it.status })
        val error = runs.single().errorMessage.orEmpty()
        assertTrue(error, error.contains("web_watch_no_judge"))
    }
}
