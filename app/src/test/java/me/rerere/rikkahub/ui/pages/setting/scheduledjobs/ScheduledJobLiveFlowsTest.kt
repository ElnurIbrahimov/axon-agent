package me.rerere.rikkahub.ui.pages.setting.scheduledjobs

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ScheduledJobEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.repository.ScheduledJobRepository
import me.rerere.rikkahub.data.repository.ScheduledJobRunRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The job page reads the job and its history live: Run now used to show nothing until he left and
 * came back, and a job missing from the database (an old link from the Runs page) read "No
 * scheduled jobs yet". A manual run never moves lastRunAtMs, so the lists say when a job last
 * fired from its history. Real DAO, in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScheduledJobLiveFlowsTest {

    private lateinit var db: AppDatabase
    private lateinit var jobs: ScheduledJobRepository
    private lateinit var runs: ScheduledJobRunRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        jobs = ScheduledJobRepository(db.scheduledJobDao(), db.pinnedGrantDao())
        runs = ScheduledJobRunRepository(db.scheduledJobRunDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val job = ScheduledJobEntity(
        id = "job-1",
        name = "Evening check-in",
        prompt = "Ask Sam how the day went",
        assistantId = "assistant-1",
        scheduleType = "cron",
        cronExpression = "0 19 * * *",
        createdAtMs = 1L,
    )

    private fun runRow(id: String, startedAtMs: Long, outcome: String = "success", finishedAtMs: Long? = startedAtMs + 1, jobId: String = job.id) =
        ScheduledJobRunEntity(
            id = id,
            jobId = jobId,
            mode = "llm",
            scheduledAtMs = startedAtMs,
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            outcome = outcome,
        )

    /** Collects [flow] on a background thread for the length of [block], which waits for values. */
    private fun <T> watching(flow: Flow<T>, block: suspend (Channel<T>) -> Unit): Unit = runBlocking {
        val seen = Channel<T>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { flow.collect { seen.send(it) } }
        try {
            block(seen)
        } finally {
            collector.cancel()
        }
    }

    /** The first value from here on that matches; the flow must get there within ten seconds. */
    private suspend fun <T> Channel<T>.awaitValue(predicate: (T) -> Boolean): T = withTimeout(10_000) {
        var value = receive()
        while (!predicate(value)) value = receive()
        value
    }

    @Test
    fun `the job flow is null for an unknown id, the row once stored, and null again once deleted`() =
        watching(jobs.observeById(job.id)) { seen ->
            assertNull(seen.awaitValue { true })
            jobs.upsert(job)
            assertEquals("Evening check-in", seen.awaitValue { it != null }!!.name)
            jobs.update(job.copy(name = "Evening check-in with Sam"))
            assertEquals("Evening check-in with Sam", seen.awaitValue { it != null && it.name != "Evening check-in" }!!.name)
            jobs.deleteById(job.id)
            assertNull(seen.awaitValue { it == null })
        }

    @Test
    fun `the history flow shows a run as it starts and again as it ends`() =
        watching(runs.observeRecent(job.id, 20)) { seen ->
            assertEquals(emptyList<ScheduledJobRunEntity>(), seen.awaitValue { true })
            // The worker writes the row as it starts: optimistic success, no finish time.
            runs.insert(runRow("run-1", startedAtMs = 1_000L, finishedAtMs = null))
            val started = seen.awaitValue { it.isNotEmpty() }.single()
            assertNull("still running", started.finishedAtMs)
            runs.update(started.copy(finishedAtMs = 61_000L, outcome = "failed", errorMessage = "offline"))
            val ended = seen.awaitValue { rows -> rows.single().finishedAtMs != null }.single()
            assertEquals("failed", ended.outcome)
            assertEquals(61_000L, ended.finishedAtMs)
        }

    @Test
    fun `a manual run counts as last fired and skips do not`() = runBlocking {
        runs.insert(runRow("quiet", startedAtMs = 1_000L, outcome = "skipped_quiet"))
        assertNull("a skip is not a fire", runs.observeLastRealRuns().first().firstOrNull { it.jobId == job.id })

        // A manual run: a row in the history, nothing on the job itself.
        runs.insert(runRow("manual", startedAtMs = 2_000L, finishedAtMs = null))
        assertEquals(2_000L, lastRealRun(job.id))

        runs.insert(runRow("paused", startedAtMs = 3_000L, outcome = "skipped_paused"))
        runs.insert(runRow("twin", startedAtMs = 4_000L, outcome = "concurrent_skip"))
        runs.insert(runRow("duplicate", startedAtMs = 5_000L, outcome = "process_killed_replay"))
        runs.insert(runRow("capped", startedAtMs = 6_000L, outcome = "skipped_daily_cap"))
        assertEquals("skips and suppressed duplicates never fired", 2_000L, lastRealRun(job.id))

        runs.insert(runRow("failed", startedAtMs = 7_000L, outcome = "failed"))
        assertEquals("a run that failed still fired", 7_000L, lastRealRun(job.id))

        runs.insert(runRow("other", startedAtMs = 9_000L, jobId = "job-2"))
        assertEquals("each job keeps its own", 7_000L, lastRealRun(job.id))
        assertEquals(9_000L, lastRealRun("job-2"))
    }

    @Test
    fun `the lists show the later of the job's own last run and its newest real run`() {
        assertNull(lastFiredMs(job, null))
        assertEquals(2_000L, lastFiredMs(job, 2_000L))
        assertEquals(5_000L, lastFiredMs(job.copy(lastRunAtMs = 5_000L), 2_000L))
        assertEquals(8_000L, lastFiredMs(job.copy(lastRunAtMs = 5_000L), 8_000L))
        assertEquals(5_000L, lastFiredMs(job.copy(lastRunAtMs = 5_000L), null))
    }

    private suspend fun lastRealRun(jobId: String): Long? =
        runs.observeLastRealRuns().first().firstOrNull { it.jobId == jobId }?.startedAtMs
}
