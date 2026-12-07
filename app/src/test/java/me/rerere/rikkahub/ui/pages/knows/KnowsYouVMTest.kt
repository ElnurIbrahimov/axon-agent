package me.rerere.rikkahub.ui.pages.knows

import android.app.Application
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.surprise.AreaCalibration
import me.rerere.rikkahub.data.ai.memory.surprise.ReliabilityBin
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MessageRedoDay
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Memory plan Batch 2 - "How well Axon knows you": calibration becomes score cards and reliability
 * rows, an area under ten scored guesses is still learning, an open forecast never reaches the
 * page, and the redo rate is regenerated-or-edited replies over replies, per week.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KnowsYouVMTest {

    private lateinit var db: AppDatabase

    // The database's own threads too: Room's shared default executor is used by every test in
    // the same JVM, and one left busy by an earlier test made the waits below run out on CI.
    private val dbThreads = Executors.newFixedThreadPool(2)

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(dbThreads)
            .setTransactionExecutor(dbThreads)
            .build()
    }

    // Each test runs its VMs on its own threads and cancels them before the database closes: on
    // the shared Dispatchers.IO a 5 s wait for "Don't use" ran out on CI (verify-fast 47590807530).
    private val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
    private val vms = mutableListOf<KnowsYouVM>()

    @After
    fun tearDown() {
        vms.forEach { it.viewModelScope.cancel() }
        pool.close()
        db.close()
        dbThreads.shutdownNow()
    }

    private fun area(
        name: String,
        n: Int,
        scorePct: Int? = 70,
        skill: Double? = 0.2,
        bins: List<ReliabilityBin> = emptyList(),
    ) = AreaCalibration(area = name, n = n, scorePct = scorePct, skill = skill, gap = null, bins = bins)

    private fun bin(lo: Double, hi: Double, observed: Double, n: Int) =
        ReliabilityBin(lo = lo, hi = hi, meanP = (lo + hi) / 2, observed = observed, n = n)

    private fun forecast(id: String, status: String, statement: String, scoredAt: Long? = null, note: String? = null) =
        ForecastEntity(
            id = id,
            madeAt = 1_000L,
            targetDay = "2026-11-21",
            area = "people",
            type = "contact",
            paramsJson = "{}",
            statement = statement,
            probability = 0.7,
            baseline = 0.5,
            status = status,
            outcome = if (status == "hit") 1.0 else if (status == "miss") 0.0 else null,
            scoredAt = scoredAt,
            evidenceNote = note,
        )

    @Test
    fun `areas map to score cards in page order with the verdict against habit`() {
        val rows = areaRows(
            listOf(
                area("places", n = 12, scorePct = 64, skill = -0.1),
                area("work", n = 15, scorePct = 81, skill = 0.3),
                area("people", n = 0, scorePct = null, skill = null),
            ),
        )

        assertEquals(listOf("work", "places"), rows.map { it.area })
        assertEquals(AreaRow("work", 81, 15, learning = false, verdict = HabitVerdict.BETTER), rows[0])
        assertEquals(AreaRow("places", 64, 12, learning = false, verdict = HabitVerdict.WORSE), rows[1])
    }

    @Test
    fun `an area under ten scored guesses is still learning and gets no verdict`() {
        val rows = areaRows(listOf(area("routine", n = 9, scorePct = 90, skill = 0.5), area("axon", n = 10, skill = null)))

        assertTrue(rows[0].learning)
        assertNull("a skill on nine guesses is noise", rows[0].verdict)
        assertFalse(rows[1].learning)
        assertNull("no baseline to beat, no verdict", rows[1].verdict)
    }

    @Test
    fun `reliability bins merge across areas by range, weighted by how many each holds`() {
        val rows = reliabilityRows(
            listOf(
                area("work", n = 12, bins = listOf(bin(0.6, 0.8, observed = 0.5, n = 4), bin(0.8, 1.0, observed = 1.0, n = 3))),
                area("people", n = 11, bins = listOf(bin(0.6, 0.8, observed = 0.7, n = 6), bin(0.2, 0.4, observed = 0.0, n = 0))),
            ),
        )

        assertEquals(
            listOf(ReliabilityRow(60, 80, rightPct = 62, n = 10), ReliabilityRow(80, 100, rightPct = 100, n = 3)),
            rows,
        )
    }

    @Test
    fun `only scored misses are listed, newest first, and an open forecast never is`() {
        val all = listOf(
            forecast("o1", "open", "SECRET open guess about tomorrow"),
            forecast("h1", "hit", "Opens the laptop before ten", scoredAt = 5_000L),
            forecast("m1", "miss", "Calls Ilqar", scoredAt = 4_000L, note = "no call logged"),
            forecast("m2", "miss", "Leaves the office before seven", scoredAt = 6_000L),
            forecast("a1", "abstained", "Goes to the gym", scoredAt = 6_500L),
        )

        assertTrue(withoutOpen(all).none { it.status == "open" })
        val misses = missRows(withoutOpen(all))
        assertEquals(listOf("m2", "m1"), misses.map { it.id })
        assertEquals("no call logged", misses[1].note)
        assertEquals(10, missRows((1..14).map { forecast("x$it", "miss", "miss $it", scoredAt = it.toLong()) }).size)
    }

    @Test
    fun `the page state never carries an open forecast`() = runBlocking {
        val dao = db.forecastDao()
        dao.upsert(forecast("o1", "open", "SECRET open guess about tomorrow"))
        dao.upsert(forecast("m1", "miss", "Calls Ilqar", scoredAt = System.currentTimeMillis(), note = "no call logged"))

        val state = waitForLoad(vm())

        assertEquals(listOf("Calls Ilqar"), state.misses.map { it.statement })
        assertFalse("an open forecast leaked into the page: $state", state.toString().contains("SECRET"))
    }

    @Test
    fun `the weekly redo rate is redone over replies, this week first, eight weeks back`() {
        // 2026-11-22 is a Sunday: this week starts on Monday 16 November.
        val today = LocalDate.parse("2026-11-22")
        val weeks = weeklyRedo(
            listOf(
                MessageRedoDay("2026-11-17", replies = 10, redone = 2),
                MessageRedoDay("2026-11-20", replies = 10, redone = 1),
                MessageRedoDay("2026-11-10", replies = 4, redone = 4),
                MessageRedoDay("2026-09-01", replies = 50, redone = 50),
                MessageRedoDay("not a day", replies = 3, redone = 3),
                MessageRedoDay(null, replies = 3, redone = 3),
            ),
            today,
        )

        assertEquals(8, weeks.size)
        assertEquals(LocalDate.parse("2026-11-16"), weeks[0].weekStart)
        assertEquals(RedoWeek(LocalDate.parse("2026-11-16"), replies = 20, redone = 3), weeks[0])
        assertEquals(15, weeks[0].ratePct)
        assertEquals(100, weeks[1].ratePct)
        assertNull("a week with no replies has no rate", weeks[2].ratePct)
        assertEquals(LocalDate.parse("2026-09-28"), weeks[7].weekStart)
        assertEquals("2026-09-28", redoSince(today))
    }


    @Test
    fun `a gap needs a gap note and too little of the day, and days with no record are unknown`() {
        fun row(day: String, channel: String, minutes: Int, note: String? = null) =
            ObservationCoverageEntity(day = day, channel = channel, coveredMinutes = minutes, gapNote = note)
        val days = gapDays(LocalDate.parse("2026-11-22"))
        assertEquals("2026-11-21", days.first())
        assertEquals(7, days.size)

        val gaps = coverageGaps(
            listOf(
                // Screen-on minutes are what phone_on measures: low but not a gap.
                row("2026-11-21", "phone_on", 240),
                row("2026-11-21", "places", 300, "places log off"),
                row("2026-11-21", "calls", 0, "no call log permission"),
                row("2026-11-20", "phone_on", 200),
                row("2026-11-20", "places", 1_400, "places log off"),
                row("2026-11-20", "calls", 0, "no call log permission"),
                // Outside the week: not counted.
                row("2026-11-10", "places", 0, "places log off"),
            ),
            days,
        )

        assertEquals(listOf(GapRow("places", 1), GapRow("calls", 2)), gaps)
        assertNull("no record at all: nothing to say", coverageGaps(emptyList(), days))
        assertEquals(emptyList<GapRow>(), coverageGaps(listOf(row("2026-11-21", "chat", 1_440)), days))
    }

    @Test
    fun `habits come from behaviour beliefs, and his answers are evidence`() = runBlocking {
        val repo = MemoryRepository(db.memoryDao(), database = db)
        val habit = repo.addMemory("global", "You cut long replies short most of the time")
        val plain = repo.addMemory("global", "Likes green tea")
        db.beliefDao().upsertBelief(
            MemoryBeliefEntity(
                memoryId = habit.id, sourceType = "did", conf0 = 0.6, confidence = 0.6,
                didK = 8, didN = 10, dimension = "reply_length", createdAt = 1L, updatedAt = 1L,
            ),
        )

        val vm = vm(repo)
        val state = waitForLoad(vm)
        assertEquals(listOf(HabitRow(habit.id, habit.content, 8, 10)), state.habits)
        assertTrue(state.habits.none { it.memoryId == plain.id })

        vm.answerHabit(state.habits.single(), OwnerAnswer.TRUE)
        waitUntil { db.beliefDao().evidenceFor(habit.id).any { it.channel == EvidenceChannel.OWNER && it.polarity == 1 } }
        assertTrue(habit.id in vm.noted.value)

        vm.dontUseHabit(state.habits.single())
        assertTrue(vm.state.value.habits.isEmpty())
        waitUntil { db.beliefDao().getBelief(habit.id)?.quiet == true }
    }

    @Test
    fun `Don't use on a habit rebuilds the self-model at once and reloads its text`() = runBlocking {
        val repo = MemoryRepository(db.memoryDao(), database = db)
        val habit = repo.addMemory("global", "You cut long replies short most of the time")
        db.beliefDao().upsertBelief(
            MemoryBeliefEntity(
                memoryId = habit.id, sourceType = "did", conf0 = 0.6, confidence = 0.6,
                didK = 8, didN = 10, dimension = "reply_length", createdAt = 1L, updatedAt = 1L,
            ),
        )
        val rebuilds = AtomicInteger()
        val quietAtRebuild = AtomicReference<Boolean?>(null)
        val text = AtomicReference("Keep replies short: he cuts long ones.")
        val selfModel = object : KnowsYouSelfModel {
            override suspend fun enabled(): Boolean = true

            override suspend fun preview(): String? = text.get()

            override suspend fun lessons(): List<me.rerere.rikkahub.data.ai.memory.selfmodel.Lesson> = emptyList()

            override suspend fun deleteLesson(id: String) = Unit

            override suspend fun rebuild() {
                quietAtRebuild.set(db.beliefDao().getBelief(habit.id)?.quiet)
                rebuilds.incrementAndGet()
                text.set("Nothing about reply length.")
            }
        }

        val vm = vm(repo, selfModel)
        val state = waitForLoad(vm)
        assertEquals("Keep replies short: he cuts long ones.", state.selfModelText)

        vm.dontUseHabit(state.habits.single())

        waitUntil { vm.state.value.selfModelText == "Nothing about reply length." }
        assertEquals("rebuilt once, now, not at night", 1, rebuilds.get())
        assertEquals("after the habit went quiet", true, quietAtRebuild.get())
    }

    private fun vm(
        repo: MemoryRepository = MemoryRepository(db.memoryDao(), database = db),
        selfModel: KnowsYouSelfModel = SelfModelOff,
    ) = KnowsYouVM(
        forecastDao = db.forecastDao(),
        phoneLogDao = db.phoneLogDao(),
        messageNodeDao = db.messageNodeDao(),
        beliefDao = db.beliefDao(),
        memories = repo,
        selfModel = selfModel,
        io = pool,
    ).also { vms += it }

    /** The self-model switch off: these tests are about the Batch 2 sections. */
    private object SelfModelOff : KnowsYouSelfModel {
        override suspend fun enabled(): Boolean = false

        override suspend fun preview(): String? = null

        override suspend fun lessons(): List<me.rerere.rikkahub.data.ai.memory.selfmodel.Lesson> = emptyList()

        override suspend fun deleteLesson(id: String) = Unit

        override suspend fun rebuild() = Unit
    }

    private fun waitForLoad(vm: KnowsYouVM): KnowsYouState {
        waitUntil { !vm.state.value.loading }
        return vm.state.value
    }

    private fun waitUntil(condition: suspend () -> Boolean) = runBlocking {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
