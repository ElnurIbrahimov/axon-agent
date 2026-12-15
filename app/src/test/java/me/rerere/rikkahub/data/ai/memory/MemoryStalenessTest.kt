package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.buildMemoryPrompt
import me.rerere.rikkahub.data.db.AppDatabase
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
import org.robolectric.annotation.Config
import java.time.LocalDate

/** M2/M3/M6 - a newer value retires the older one, events carry their day, accepted advice is labelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryStalenessTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = "a1"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun apply(ops: List<MemoryOp>, offered: Set<Int> = emptySet()) =
        applyMemoryOps(ops, offered, scope, sourceConversationId = "c1", repo = repo, journal = null)

    @Test
    fun `slots and days are cleaned, bad ones dropped`() {
        assertEquals("owner.home_city", normalizeSlot(" Owner.Home City "))
        assertEquals("şəbnəm.job", normalizeSlot("Şəbnəm.job"))
        assertNull(normalizeSlot("homecity"))
        assertNull(normalizeSlot(".x"))
        assertEquals(LocalDate.of(2026, 12, 3), parseIsoDay("2026-12-03"))
        assertNull(parseIsoDay("2026-02-31"))
        assertNull(parseIsoDay("2026-13-01"))
        assertNull(parseIsoDay("next tuesday"))
    }

    @Test
    fun `the reply's slot, event and source are read, and a copied slot label is not stored`() {
        val ops = parseExtractionOps(
            """{"ops":[
                {"op":"add","content":"User moved to Munich","slot":"owner.home_city"},
                {"op":"add","content":"User has a dentist appointment on 2026-12-03","event":"2026-12-03"},
                {"op":"update","id":4,"content":"(slot: owner.employer) User now works at Siemens","reason":"conflict","slot":"owner.employer"},
                {"op":"add","content":"User decided to switch to a standing desk, as the assistant suggested","source":"assistant"}
            ]}""",
        )
        val add = ops[0] as MemoryOp.Add
        assertEquals("owner.home_city", add.slot)
        assertEquals(LocalDate.of(2026, 12, 3), (ops[1] as MemoryOp.Add).eventDate)
        val update = ops[2] as MemoryOp.Update
        assertEquals("User now works at Siemens", update.content)
        assertEquals("owner.employer", update.slot)
        assertEquals(3, ops.size)
        val advice = parseExtractionOps(
            """{"ops":[{"op":"add","content":"User decided to stretch daily, as the assistant suggested","source":"assistant"}]}""",
        ).single() as MemoryOp.Add
        assertTrue(advice.fromAssistant)
        assertFalse((ops[0] as MemoryOp.Add).fromAssistant)
    }

    @Test
    fun `a new value of a slot marks the older row, which recall then flags`() = runBlocking {
        val berlin = apply(listOf(MemoryOp.Add("User lives in Berlin", slot = "owner.home_city"))).added.single()
        val munich = apply(listOf(MemoryOp.Add("User moved to Munich for a new job", slot = "owner.home_city"))).added.single()
        val rows = repo.getMemoriesOfAssistant(scope).associateBy { it.id }
        assertTrue(isSuspectStale(rows.getValue(berlin).tags))
        assertFalse(isSuspectStale(rows.getValue(munich).tags))
        assertEquals("owner.home_city", memorySlotOf(rows.getValue(munich).tags))
        assertTrue("both rows are kept", rows.size == 2)
        assertEquals(emptyList<String>(), userTags(rows.getValue(berlin).tags))

        val prompt = buildMemoryPrompt(rows.values.toList())
        assertTrue(prompt, prompt.contains("\"note\": \"may be outdated - see #$munich\""))
    }

    @Test
    fun `an update with a conflict clears the stale mark on the row it rewrites`() = runBlocking {
        val old = apply(listOf(MemoryOp.Add("User works at Bosch", slot = "owner.employer"))).added.single()
        apply(listOf(MemoryOp.Add("User started at Siemens", slot = "owner.employer")))
        assertTrue(isSuspectStale(repo.getMemoriesOfAssistant(scope).single { it.id == old }.tags))
        apply(listOf(MemoryOp.Update(old, "User works at Siemens again", reason = "conflict", slot = "owner.employer")), offered = setOf(old))
        val rows = repo.getMemoriesOfAssistant(scope)
        assertFalse(isSuspectStale(rows.single { it.id == old }.tags))
        assertEquals(1, rows.count { isSuspectStale(it.tags) })
    }

    @Test
    fun `events say whether they passed and accepted advice says where it came from`() = runBlocking {
        val today = LocalDate.now()
        val past = apply(listOf(MemoryOp.Add("User had knee surgery", eventDate = today.minusDays(3)))).added.single()
        val next = apply(listOf(MemoryOp.Add("User flies to Tokyo", eventDate = today.plusDays(9)))).added.single()
        val advice = apply(listOf(MemoryOp.Add("User decided to stretch every morning, as the assistant suggested", fromAssistant = true))).added.single()
        val prompt = buildMemoryPrompt(repo.getMemoriesOfAssistant(scope))
        assertTrue(prompt, prompt.contains("\"event_date\": \"${today.minusDays(3)} (past)\""))
        assertTrue(prompt, prompt.contains("\"event_date\": \"${today.plusDays(9)} (upcoming)\""))
        assertTrue(prompt, prompt.contains("suggested by the assistant, accepted by the owner"))
        val tags = repo.getMemoriesOfAssistant(scope).associate { it.id to it.tags }
        assertEquals(today.minusDays(3), memoryEventDate(tags[past]))
        assertTrue(isFromAssistant(tags[advice]))
        assertFalse(isFromAssistant(tags[next]))
    }

    @Test
    fun `the journal's inferred text never rewrites or extends his own row`() = runBlocking {
        val inferred = me.rerere.rikkahub.data.ai.memory.belief.Provenance(me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.INFERRED)
        val his = repo.addMemory(scope, "User lives in Baku").id
        // Longer, same subject: the "richer text wins" merge used to put the model's words in his row.
        repo.reconcileExtracted(scope, "User lives in Baku with a view of the sea", provenance = inferred)
        // Shorter with two new words: the append branch used to add them to his row.
        val long = repo.addMemory(scope, "User drinks coffee in the morning at home with milk").id
        repo.reconcileExtracted(scope, "User drinks coffee only after the morning", provenance = inferred)

        val rows = repo.getMemoriesOfAssistant(scope).associateBy { it.id }
        assertEquals("User lives in Baku", rows.getValue(his).content)
        assertEquals("User drinks coffee in the morning at home with milk", rows.getValue(long).content)
        assertEquals(4, rows.size)
        assertEquals(
            me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.SAID,
            repo.beliefs!!.view(his)!!.source,
        )
    }

    @Test
    fun `the journal's inferred text still merges into its own earlier inference`() = runBlocking {
        val inferred = me.rerere.rikkahub.data.ai.memory.belief.Provenance(me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.INFERRED)
        val first = repo.reconcileExtracted(scope, "Ongoing: planning the Lisbon trip", provenance = inferred).id
        repo.reconcileExtracted(scope, "Ongoing: planning the Lisbon trip by train", provenance = inferred)

        assertEquals("Ongoing: planning the Lisbon trip by train", repo.getMemoriesOfAssistant(scope).single { it.id == first }.content)
    }

    @Test
    fun `the app's marks ride on top of the owner's five tags`() = runBlocking {
        val id = apply(listOf(MemoryOp.Add("User's project Axon ships weekly", slot = "axon.release_cadence_for_the_phone_app"))).added.single()
        repo.mergeTags(id, listOf("one", "two", "three", "four", "five", "six"))
        val tags = repo.getMemoriesOfAssistant(scope).single().tags
        assertEquals(listOf("one", "two", "three", "four", "five"), userTags(tags))
        assertEquals("axon.release_cadence_for_the_phone_app", memorySlotOf(tags))
    }
}
