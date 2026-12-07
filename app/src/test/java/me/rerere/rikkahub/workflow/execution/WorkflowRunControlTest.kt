package me.rerere.rikkahub.workflow.execution

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.room.Room
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import me.rerere.rikkahub.workflow.condition.ContextProvider
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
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

/** Stop, resume and the run gates, through the real engine with an in-memory database. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WorkflowRunControlTest {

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
                single { me.rerere.ai.provider.ProviderManager(okhttp3.OkHttpClient(), context) }
            })
        }
        engine = WorkflowEngine(
            repo,
            SettingsStore(context, scope, dataStore),
            ContextProvider(context),
            WorkflowActionRunner(),
            toolSurface = { emptyList() },
        )
    }

    @After
    fun tearDown() {
        stopKoin()
        scope.cancel()
        db.close()
    }

    private suspend fun waitWorkflow(id: String) = repo.upsert(
        WorkflowDefinition(
            id = id,
            name = id,
            trigger = TriggerSpec.Manual,
            actions = listOf(WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 0.5) })),
        ),
    )

    private fun engineWith(prefs: Preferences) = WorkflowEngine(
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

    @Test
    fun `a run he asks for goes ahead in quiet hours, a pause still holds it`() = runBlocking {
        // A manual run (the home-screen shortcut, workflow_run) was skipped as quiet hours while
        // the shortcut said "running".
        val hour = java.time.LocalTime.now().hour
        val quietStart = androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_start_hour")
        val quietEnd = androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_end_hour")
        val quiet = androidx.datastore.preferences.core.preferencesOf(quietStart to hour, quietEnd to (hour + 2) % 24)
        waitWorkflow("q")

        assertEquals(WorkflowRunStatus.SKIPPED_QUIET, engineWith(quiet).fire("q").status)
        assertEquals(WorkflowRunStatus.SUCCESS, engineWith(quiet).fire("q", manual = true).status)

        val paused = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.longPreferencesKey("automations_paused_until_ms") to System.currentTimeMillis() + 3_600_000L,
        )
        assertEquals(WorkflowRunStatus.SKIPPED_PAUSED, engineWith(paused).fire("q", manual = true).status)
    }

    @Test
    fun `a chain from a triggered run is held in quiet hours without failing its root, one from his own run goes ahead`() = runBlocking {
        // Every chained run counted as his: a triggered workflow that started just before quiet
        // hours ran its next workflow inside them. Holding that link then failed the root, with
        // "SKIPPED_QUIET" in a failure notification that sounded inside quiet hours.
        org.robolectric.Shadows.shadowOf(context).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val notifications = org.robolectric.Shadows.shadowOf(
            context.getSystemService(android.app.NotificationManager::class.java),
        )
        val hour = java.time.LocalTime.now().hour
        val quiet = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_start_hour") to hour,
            androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_end_hour") to (hour + 2) % 24,
        )
        val prefs = kotlinx.coroutines.flow.MutableStateFlow<Preferences>(emptyPreferences())
        val engine = WorkflowEngine(
            repo,
            SettingsStore(
                context,
                scope,
                object : DataStore<Preferences> {
                    override val data: Flow<Preferences> = prefs
                    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = transform(prefs.value)
                },
            ),
            ContextProvider(context),
            WorkflowActionRunner(),
            toolSurface = { emptyList() },
        )
        repo.upsert(
            WorkflowDefinition(
                id = "root",
                name = "root",
                trigger = TriggerSpec.Manual,
                actions = listOf(
                    WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 1.0) }),
                    WorkflowAction(tool = RUN_WORKFLOW_STEP_TOOL, args = buildJsonObject { put("workflow_id", "child") }),
                ),
            ),
        )
        waitWorkflow("child")

        // The triggered root starts before quiet hours; they begin while it waits.
        val triggered = async(Dispatchers.Default) { engine.fire("root") }
        val until = System.currentTimeMillis() + 20_000
        while (engine.activeRuns.value["root"]?.status != "running" && System.currentTimeMillis() < until) delay(10)
        prefs.value = quiet
        val outcome = triggered.await()

        assertEquals("the held link is a finished step", WorkflowRunStatus.SUCCESS, outcome.status)
        assertTrue(outcome.summary, outcome.summary.contains("held: quiet hours"))
        assertTrue(outcome.summary, !outcome.summary.contains("SKIPPED_"))
        assertEquals("no failure notification", 0, notifications.allNotifications.size)
        assertEquals("his own run's chain goes ahead", WorkflowRunStatus.SUCCESS, engine.fire("root", manual = true).status)
    }

    @Test
    fun `a chain link that is not run fails its root in plain words`() = runBlocking {
        repo.upsert(
            WorkflowDefinition(
                id = "root",
                name = "root",
                trigger = TriggerSpec.Manual,
                actions = listOf(WorkflowAction(tool = RUN_WORKFLOW_STEP_TOOL, args = buildJsonObject { put("workflow_id", "off") })),
            ),
        )
        waitWorkflow("off")
        repo.setEnabled("off", false)

        val outcome = engine.fire("root", manual = true)

        assertEquals(WorkflowRunStatus.FAILED, outcome.status)
        assertTrue(outcome.error, outcome.error.orEmpty().contains("not run: it is turned off"))
        assertTrue(outcome.error, !outcome.error.orEmpty().contains("SKIPPED_"))
    }

    @Test
    fun `a stop pressed while nothing runs does not abort the next run`() = runBlocking {
        waitWorkflow("wf1")

        engine.requestAbort("wf1")
        val next = engine.fire("wf1", manual = true)

        assertEquals(next.error, WorkflowRunStatus.SUCCESS, next.status)
    }

    @Test
    fun `a page watcher with no cap of its own stops at 12 runs a day`() = runBlocking {
        // A noisy page fired up to every 15 minutes and used up the shared 100 background runs
        // a day that scheduled jobs and every other workflow draw on.
        repo.upsert(
            WorkflowDefinition(
                id = "watch",
                name = "watch",
                trigger = TriggerSpec.WebWatch(url = "https://example.com"),
                actions = listOf(WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 0.5) })),
            ),
        )

        assertEquals(false, engine.capOrCooldownHolds("watch"))
        val outcomes = (1..13).map { engine.fire("watch").status }

        assertEquals(List(12) { WorkflowRunStatus.SUCCESS } + WorkflowRunStatus.SKIPPED_DAILY_CAP, outcomes)
        // The watcher asks before paying for a judge call whose fire could not run.
        assertEquals(true, engine.capOrCooldownHolds("watch"))
    }

    @Test
    fun `noisy skips stay out of the shared run ledger but keep their history`() = runBlocking {
        // Every skip opened a row in the shared 1,000-row agent-run ledger, so a noisy trigger
        // pushed the other pillars' real runs out of it.
        val wait = listOf(WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", 0.1) }))
        waitWorkflow("off")
        repo.setEnabled("off", false)
        repo.upsert(WorkflowDefinition(id = "cool", name = "cool", trigger = TriggerSpec.Manual, cooldownSeconds = 3600, actions = wait))
        repo.upsert(
            WorkflowDefinition(
                id = "never",
                name = "never",
                trigger = TriggerSpec.Manual,
                conditions = listOf(me.rerere.rikkahub.workflow.model.ConditionSpec.DayOfWeekIn(days = emptyList(), invert = true)),
                actions = wait,
            ),
        )

        assertEquals(WorkflowRunStatus.SKIPPED_DISABLED, engine.fire("off").status)
        assertEquals(WorkflowRunStatus.SUCCESS, engine.fire("cool").status)
        assertEquals(WorkflowRunStatus.SKIPPED_COOLDOWN, engine.fire("cool").status)
        assertEquals(WorkflowRunStatus.SKIPPED_CONDITIONS, engine.fire("never").status)

        val ledger = AgentRunRepository(db.agentRunDao())
        val kind = me.rerere.rikkahub.data.agentrun.AgentRunKind.Workflow
        assertEquals(0, ledger.getByDomainId(kind, "off").size)
        assertEquals("only the real run", 1, ledger.getByDomainId(kind, "cool").size)
        assertEquals(0, ledger.getByDomainId(kind, "never").size)
        assertEquals(listOf(WorkflowRunStatus.SKIPPED_DISABLED), repo.lastRuns("off").map { it.status })
        assertEquals(2, repo.lastRuns("cool").size)
        assertEquals(listOf(WorkflowRunStatus.SKIPPED_CONDITIONS), repo.lastRuns("never").map { it.status })

        // A day-long pause, quiet hours and a daily cap skip every event too: none takes a row.
        repo.upsert(WorkflowDefinition(id = "once", name = "once", trigger = TriggerSpec.Manual, maxRunsPerDay = 1, actions = wait))
        assertEquals(WorkflowRunStatus.SUCCESS, engine.fire("once").status)
        assertEquals(WorkflowRunStatus.SKIPPED_DAILY_CAP, engine.fire("once").status)
        assertEquals("only the real run", 1, ledger.getByDomainId(kind, "once").size)
        val hour = java.time.LocalTime.now().hour
        val quiet = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_start_hour") to hour,
            androidx.datastore.preferences.core.intPreferencesKey("automation_quiet_end_hour") to (hour + 2) % 24,
        )
        val paused = androidx.datastore.preferences.core.preferencesOf(
            androidx.datastore.preferences.core.longPreferencesKey("automations_paused_until_ms") to System.currentTimeMillis() + 3_600_000L,
        )
        waitWorkflow("held")
        assertEquals(WorkflowRunStatus.SKIPPED_QUIET, engineWith(quiet).fire("held").status)
        assertEquals(WorkflowRunStatus.SKIPPED_PAUSED, engineWith(paused).fire("held").status)
        assertEquals(0, ledger.getByDomainId(kind, "held").size)
        assertEquals(
            setOf(WorkflowRunStatus.SKIPPED_QUIET, WorkflowRunStatus.SKIPPED_PAUSED),
            repo.lastRuns("held").map { it.status }.toSet(),
        )
    }

    @Test
    fun `two workflows that run each other never deadlock`() = runBlocking {
        // Each held its own lock while its run_workflow step waited for the other's, so both
        // hung until the 10-minute run budget.
        // Both first steps meet at one latch, so each run holds its own lock before either chains.
        // A failed run lets go of its lock right after it closes its history row, and the other
        // run's link could still be on its way to it: that link then ran it and was refused as a
        // loop instead of finding it busy (106 of 300 runs in a loop). So no FAILED row closes
        // until both runs are closing; a run the timeout cancels closes as ABORTED and never waits.
        val arrived = java.util.concurrent.atomic.AtomicInteger()
        val bothRunning = kotlinx.coroutines.CompletableDeferred<Unit>()
        val closing = java.util.concurrent.atomic.AtomicInteger()
        val bothClosing = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runDao = db.workflowRunDao()
        val closeTogether = object : WorkflowRunDao by runDao {
            override suspend fun updateOutcome(rowId: Long, status: String, durationMs: Long, errorMessage: String?): Int {
                if (status == WorkflowRunStatus.FAILED.name) {
                    if (closing.incrementAndGet() == 2) bothClosing.complete(Unit)
                    bothClosing.await()
                }
                return runDao.updateOutcome(rowId, status, durationMs, errorMessage)
            }
        }
        val engine = WorkflowEngine(
            WorkflowRepository(db.workflowDao(), closeTogether),
            SettingsStore(context, scope, dataStore),
            ContextProvider(context),
            WorkflowActionRunner(),
            toolSurface = {
                listOf(
                    Tool(
                        name = "post_notification",
                        description = "fake: waits until both runs are here",
                        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                        execute = {
                            if (arrived.incrementAndGet() == 2) bothRunning.complete(Unit)
                            bothRunning.await()
                            listOf(UIMessagePart.Text("ok"))
                        },
                    ),
                )
            },
        )
        fun chained(id: String, other: String) = WorkflowDefinition(
            id = id,
            name = id,
            trigger = TriggerSpec.Manual,
            actions = listOf(
                WorkflowAction(tool = "post_notification", args = JsonObject(emptyMap())),
                WorkflowAction(tool = RUN_WORKFLOW_STEP_TOOL, args = buildJsonObject { put("workflow_id", other) }),
            ),
        )
        repo.upsert(chained("ping", "pong"))
        repo.upsert(chained("pong", "ping"))

        val both = kotlinx.coroutines.withTimeoutOrNull(20_000) {
            val ping = async(Dispatchers.Default) { engine.fire("ping", manual = true) }
            val pong = async(Dispatchers.Default) { engine.fire("pong", manual = true) }
            listOf(ping.await(), pong.await())
        }

        assertTrue("both runs end instead of waiting on each other", both != null)
        both!!.forEach { outcome ->
            assertEquals(WorkflowRunStatus.FAILED, outcome.status)
            assertTrue(outcome.error, outcome.error.orEmpty().contains("is already running"))
        }
    }

    /** A run the system killed after its first step: the history row and checkpoint it left. */
    private suspend fun interrupted(id: String) =
        RunCheckpoint(repo.beginFire(id, System.currentTimeMillis()), id, System.currentTimeMillis(), "ledger", 0, runContext())

    private fun weatherWorkflow(id: String, waitSeconds: Double) = WorkflowDefinition(
        id = id,
        name = id,
        trigger = TriggerSpec.Manual,
        actions = listOf(
            WorkflowAction(tool = WAIT_ACTION_TOOL, args = buildJsonObject { put("seconds", waitSeconds) }),
            WorkflowAction(tool = "get_weather", args = JsonObject(emptyMap())),
        ),
    )

    private val weatherCalls = mutableListOf<String>()

    private fun engineWithWeather() = WorkflowEngine(
        repo,
        SettingsStore(context, scope, dataStore),
        ContextProvider(context),
        WorkflowActionRunner(),
        toolSurface = {
            listOf(
                Tool(
                    name = "get_weather",
                    description = "fake",
                    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                    execute = { weatherCalls += "get_weather"; listOf(UIMessagePart.Text("sunny")) },
                ),
            )
        },
    )

    @Test
    fun `a disabled workflow's interrupted run is closed, not resumed`() = runBlocking {
        // Resume ran the rest of the steps without the gates a fire checks: a workflow the
        // owner disabled (or paused) after the crash still acted on the next launch.
        val engine = engineWithWeather()
        repo.upsert(weatherWorkflow("wf2", 0.5))
        repo.setEnabled("wf2", false)

        val outcome = engine.resume(interrupted("wf2"))

        assertEquals(emptyList<String>(), weatherCalls)
        assertTrue(outcome.error, outcome.error.orEmpty().startsWith("process_lost: not resumed"))
    }

    private val holds = java.util.concurrent.atomic.AtomicInteger()
    private val releases = java.util.concurrent.atomic.AtomicInteger()
    private val heldInStep = java.util.Collections.synchronizedList(mutableListOf<Int>())
    private val heldAtClose = java.util.Collections.synchronizedList(mutableListOf<Int>())

    private val countedHold: () -> (() -> Unit) = {
        holds.incrementAndGet()
        val release: () -> Unit = { releases.incrementAndGet() }
        release
    }

    /**
     * An engine whose foreground hold is counted: the weather step and every write that closes a
     * history row note how many holds were open at that moment.
     */
    private fun engineWithHold(hold: () -> (() -> Unit) = countedHold): WorkflowEngine {
        val runDao = db.workflowRunDao()
        val watching = object : WorkflowRunDao by runDao {
            override suspend fun updateOutcome(rowId: Long, status: String, durationMs: Long, errorMessage: String?): Int {
                heldAtClose += holds.get() - releases.get()
                return runDao.updateOutcome(rowId, status, durationMs, errorMessage)
            }
        }
        return WorkflowEngine(
            WorkflowRepository(db.workflowDao(), watching),
            SettingsStore(context, scope, dataStore),
            ContextProvider(context),
            WorkflowActionRunner(),
            toolSurface = {
                listOf(
                    Tool(
                        name = "get_weather",
                        description = "fake",
                        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
                        execute = { heldInStep += holds.get() - releases.get(); listOf(UIMessagePart.Text("sunny")) },
                    ),
                )
            },
            holdForeground = hold,
        )
    }

    @Test
    fun `a run holds the foreground through its steps and its closing history write`() = runBlocking {
        // A workflow started by an event, at boot or from the home-screen shortcut ran on a wake
        // lock alone, so an idle phone could cut it off part-way and leave it showing as interrupted.
        val engine = engineWithHold()
        repo.upsert(weatherWorkflow("fg", 0.5))

        assertEquals(WorkflowRunStatus.SUCCESS, engine.fire("fg").status)

        assertEquals("one hold for the run", 1, holds.get())
        assertEquals("let go when the run ended", 1, releases.get())
        assertEquals("held while the step ran", listOf(1), heldInStep.toList())
        assertEquals("held while the history row was closed", listOf(1), heldAtClose.toList())

        repo.setEnabled("fg", false)
        assertEquals(WorkflowRunStatus.SKIPPED_DISABLED, engine.fire("fg").status)
        assertEquals("a skipped fire takes no hold", 1, holds.get())
    }

    @Test
    fun `a stopped run lets go of the foreground hold`() = runBlocking {
        val engine = engineWithHold()
        repo.upsert(weatherWorkflow("fg", 30.0))

        val run = async(Dispatchers.Default) { engine.fire("fg") }
        val until = System.currentTimeMillis() + 20_000
        while (engine.activeRuns.value["fg"]?.status != "running" && System.currentTimeMillis() < until) delay(10)
        run.cancel()
        run.join()

        assertEquals(1, holds.get())
        assertEquals(1, releases.get())
        assertEquals("the stopped run's row is closed under the hold", listOf(1), heldAtClose.toList())
    }

    @Test
    fun `a resumed run holds the foreground too`() = runBlocking {
        // A run the system killed resumes at the next start, usually with nothing on screen.
        val engine = engineWithHold()
        repo.upsert(weatherWorkflow("fg", 0.5))

        val outcome = engine.resume(interrupted("fg"))

        assertEquals(outcome.error, WorkflowRunStatus.SUCCESS, outcome.status)
        assertEquals(1, holds.get())
        assertEquals(1, releases.get())
        assertEquals(listOf(1), heldInStep.toList())
    }

    @Test
    fun `a schedule worker already in the foreground takes no second hold`() = runBlocking {
        val engine = engineWithHold()
        repo.upsert(weatherWorkflow("fg", 0.5))

        val outcome = kotlinx.coroutines.withContext(PromotedWorkflowWorker()) { engine.fire("fg") }

        assertEquals(WorkflowRunStatus.SUCCESS, outcome.status)
        assertEquals(0, holds.get())
        assertEquals(listOf(0), heldInStep.toList())
    }

    @Test
    fun `a refused foreground hold does not stop the run`() = runBlocking {
        val engine = engineWithHold(hold = { error("foreground start not allowed") })
        repo.upsert(weatherWorkflow("fg", 0.5))

        assertEquals(WorkflowRunStatus.SUCCESS, engine.fire("fg").status)
        assertEquals(listOf(0), heldInStep.toList())
    }

    @Test
    fun `a resumed run can be stopped`() = runBlocking {
        // Resume never published the run or checked the Stop button, so a resumed run could
        // not be stopped.
        val engine = engineWithWeather()
        repo.upsert(weatherWorkflow("wf3", 2.0))

        val run = async(Dispatchers.Default) { engine.resume(interrupted("wf3")) }
        val until = System.currentTimeMillis() + 20_000
        while (engine.activeRuns.value["wf3"]?.status != "running" && System.currentTimeMillis() < until) delay(10)
        engine.requestAbort("wf3")
        val outcome = run.await()

        assertEquals(WorkflowRunStatus.ABORTED, outcome.status)
        assertEquals(emptyList<String>(), weatherCalls)
    }
}
