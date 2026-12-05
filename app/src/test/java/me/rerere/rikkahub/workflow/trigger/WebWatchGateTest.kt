package me.rerere.rikkahub.workflow.trigger

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.room.Room
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
 * A page watcher's change goes to the judge only when a fire could run. A change the judge did
 * not weigh because a pause, quiet hours or the day's 24 judge calls held it is still news; one a
 * cap or a cooldown settles is recorded as seen. Through the real engine and the real store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebWatchGateTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val scope = AppScope()
    private lateinit var db: AppDatabase
    private lateinit var repo: WorkflowRepository
    private val today = "2026-11-30"
    private val spec = TriggerSpec.WebWatch(url = "https://shop.example/laptop", instruction = "the price drops below 500")
    private var judgeCalls = 0
    private val judge: suspend (String) -> String? = { judgeCalls++; """{"matters": false, "summary": "no drop"}""" }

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
                single { me.rerere.ai.provider.ProviderManager(okhttp3.OkHttpClient(), context) }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
    }

    private fun engineWith(prefs: Preferences = emptyPreferences()) = WorkflowEngine(
        repo,
        SettingsStore(
            context,
            scope,
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow { emit(prefs) }
                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = transform(prefs)
            },
        ),
        ContextProvider(context),
        WorkflowActionRunner(),
        toolSurface = { emptyList() },
    )

    private suspend fun watcher(id: String, cooldownSeconds: Int = 0) = repo.upsert(
        WorkflowDefinition(
            id = id,
            name = id,
            trigger = spec,
            cooldownSeconds = cooldownSeconds,
            actions = listOf(WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 0.1) })),
        ),
    )

    @Test
    fun `a spent judge budget leaves the change for a check that can weigh it`() = runBlocking {
        // The budget branch saved the page: a price drop after the 24th call became the baseline
        // unweighed, and the next day's diff no longer held it.
        watcher("w1")
        val store = WebWatchStore(context)
        store.save("w1", "Price: 549")
        repeat(JUDGE_PER_DAY) { store.takeJudge("w1", today) }

        weighWatchChange("w1", spec, "Price: 480", listOf("Price: 480"), store, engineWith(), judge, today)

        assertEquals(0, judgeCalls)
        assertEquals("still news", "Price: 549", store.text("w1"))
        assertEquals(0, store.failures("w1"))
    }

    @Test
    fun `while automations are paused the judge waits and the change stays news`() = runBlocking {
        watcher("w2")
        val store = WebWatchStore(context)
        store.save("w2", "Price: 549")
        val paused = preferencesOf(longPreferencesKey("automations_paused_until_ms") to System.currentTimeMillis() + 3_600_000L)

        weighWatchChange("w2", spec, "Price: 480", listOf("Price: 480"), store, engineWith(paused), judge, today)

        assertEquals(0, judgeCalls)
        assertEquals("Price: 549", store.text("w2"))
    }

    @Test
    fun `a cooldown settles the change without asking the judge`() = runBlocking {
        watcher("w3", cooldownSeconds = 3600)
        val engine = engineWith()
        assertEquals(WorkflowRunStatus.SUCCESS, engine.fire("w3").status)
        val store = WebWatchStore(context)
        store.save("w3", "Price: 549")

        weighWatchChange("w3", spec, "Price: 480", listOf("Price: 480"), store, engine, judge, today)

        assertEquals(0, judgeCalls)
        assertEquals("Price: 480", store.text("w3"))
    }

    @Test
    fun `with budget and no gate the judge weighs the change`() = runBlocking {
        watcher("w4")
        val store = WebWatchStore(context)
        store.save("w4", "Price: 549")

        weighWatchChange("w4", spec, "Price: 480", listOf("Price: 480"), store, engineWith(), judge, today)

        assertEquals(1, judgeCalls)
        assertEquals("judged not to matter: settled", "Price: 480", store.text("w4"))
    }
}
