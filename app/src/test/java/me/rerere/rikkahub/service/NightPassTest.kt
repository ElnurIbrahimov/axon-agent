package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import androidx.work.WorkInfo
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.isSuspectStale
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.testsupport.TestWorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The nightly memory pass: the steps that must run go first, the pass keeps to its time budget,
 * it runs once a day at about 03:30, and the staleness step neither repays a rerun nor lets
 * Axon's own inferences make his facts look outdated.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NightPassTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val pool = MemoryRepository.GLOBAL_MEMORY_ID

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private fun step(name: String, ran: MutableList<String>, body: suspend () -> Unit = {}): Pair<String, suspend () -> Unit> =
        name to {
            ran += name
            body()
        }

    @Test
    fun `decay, reminders and the self-model run before any model step, and the self-model again last`() = runBlocking {
        val ran = mutableListOf<String>()
        val worker = listOf("page", "insights", "staleness", "lessons", "self_model", "decay", "reminders").map { step(it, ran) }

        runNightlySteps(nightOrder(worker))

        assertEquals(
            listOf("decay", "reminders", "self_model", "page", "insights", "staleness", "lessons", "self_model"),
            ran,
        )
    }

    @Test
    fun `steps past the night's time budget are left for the next night`() = runBlocking {
        var now = 0L
        val ran = mutableListOf<String>()
        val steps = listOf(
            step("decay", ran) { now += 1_000 },
            step("page", ran) { now += 5_000 },
            step("staleness", ran) { now += 5_000 },
            step("lessons", ran),
        )

        val outcome = runNightWithinBudget(steps, budgetMs = 8_000, clock = { now })

        assertEquals(listOf("decay", "page", "staleness"), ran)
        assertEquals(listOf("lessons"), outcome.skipped)
        assertTrue(outcome.failed.isEmpty())
    }

    @Test
    fun `a step still running when the time runs out is stopped there`() = runBlocking {
        val ran = mutableListOf<String>()
        val steps = listOf(
            step("staleness", ran) { delay(60_000) },
            step("lessons", ran),
        )

        val outcome = runNightWithinBudget(steps, budgetMs = 200, clock = { System.nanoTime() / 1_000_000 })

        assertEquals(listOf("staleness"), ran)
        assertEquals(listOf("staleness", "lessons"), outcome.skipped)
    }

    @Test
    fun `the next run is 03 30, or soon when the day's pass has not run`() {
        val day = LocalDate.of(2026, 12, 14)
        assertEquals(day.atTime(3, 30), nextNightRun(day.atTime(1, 0), lastDoneDay = day.minusDays(1)))
        assertEquals(day.plusDays(1).atTime(3, 30), nextNightRun(day.atTime(10, 0), lastDoneDay = day))
        assertEquals(day.atTime(10, 15), nextNightRun(day.atTime(10, 0), lastDoneDay = day.minusDays(1)))
        // No pass on record (this version's first start): today's may have run already.
        assertEquals(day.plusDays(1).atTime(3, 30), nextNightRun(day.atTime(10, 0), lastDoneDay = null))
    }

    @Test
    fun `each start re-aligns the drifted schedule to 03 30`() {
        TestWorkManager.init(context)
        try {
            val day = LocalDate.of(2026, 12, 14)
            NightPassLog.markDone(context, day)
            fun nextRun() = TestWorkManager.infos(context, MemoryDreamWorker.WORK_NAME)
                .single { it.state == WorkInfo.State.ENQUEUED }.nextScheduleTimeMillis
            fun millis(at: LocalDateTime) = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

            MemoryDreamWorker.schedule(context, now = day.atTime(14, 0))
            assertEquals(millis(day.plusDays(1).atTime(3, 30)), nextRun())

            // The pass drifted to the afternoon; the next start pulls it back.
            NightPassLog.markDone(context, day.plusDays(1))
            MemoryDreamWorker.schedule(context, now = day.plusDays(1).atTime(15, 0))
            assertEquals(millis(day.plusDays(2).atTime(3, 30)), nextRun())
        } finally {
            TestWorkManager.shutdown(context)
        }
    }

    private suspend fun oldRow(text: String): Int {
        val old = System.currentTimeMillis() - 300L * 24 * 60 * 60 * 1000
        val id = db.memoryDao().insertMemory(MemoryEntity(assistantId = pool, content = text, createdAt = old, updatedAt = old)).toInt()
        repo.beliefs!!.recordNew(id, Provenance(BeliefSource.SAID, conversationId = "c0"))
        return id
    }

    @Test
    fun `the journal's own inferences never make his facts look outdated`() = runBlocking {
        val baku = oldRow("User lives in Baku")
        repo.reconcileExtracted(pool, "Ongoing: considering a move to Berlin", provenance = Provenance(BeliefSource.INFERRED))
        var asks = 0

        val marked = markStaleRowsIn(repo, pool, System.currentTimeMillis()) { asks++; "$baku|STALE" }

        assertEquals(0, marked)
        assertEquals("an inference sets nothing off", 0, asks)
        assertFalse(isSuspectStale(repo.getByIds(listOf(baku)).single().tags))
    }

    @Test
    fun `a journal item that repeats his own fact leaves his row's tags alone`() = runBlocking {
        val his = repo.addMemory(pool, "User lives in Baku", sourceConversationId = "c1")

        rememberJournalItem(repo, pool, me.rerere.rikkahub.data.ai.memory.JournalMemory("User lives in Baku", "decision"))

        assertEquals(null, me.rerere.rikkahub.data.ai.memory.memoryKindOf(repo.getByIds(listOf(his.id)).single().tags))
        // A new inference still gets its kind.
        rememberJournalItem(repo, pool, me.rerere.rikkahub.data.ai.memory.JournalMemory("Ongoing: planning the Lisbon trip", "project"))
        val page = repo.getMemoriesOfAssistant(pool).single { it.content.startsWith("Ongoing") }
        assertEquals("project", me.rerere.rikkahub.data.ai.memory.memoryKindOf(page.tags))
    }

    @Test
    fun `a rerun of the night does not pay again for rows it judged`() = runBlocking {
        val baku = oldRow("User lives in Baku")
        repo.addMemory(pool, "User started a new job in Munich", sourceConversationId = "c1")
        var asks = 0
        val ask: suspend (String) -> String? = { asks++; "$baku|KEEP" }

        markStaleRowsIn(repo, pool, System.currentTimeMillis(), ask)
        // The system stopped the night and WorkManager ran it again.
        markStaleRowsIn(repo, pool, System.currentTimeMillis(), ask)

        assertEquals(1, asks)
    }
}
