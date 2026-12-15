package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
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
 * What one extraction batch actually does to a real store (in-memory Room): the shared
 * applyMemoryOps every extraction path and the memory evals go through.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryOpsApplierTest {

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
    fun `a paraphrase inside one batch is saved once`() = runBlocking {
        val result = apply(
            listOf(
                MemoryOp.Add("User's sister Nigar lives in Baku"),
                MemoryOp.Add("User's sister Nigar lives in Baku now"),
            ),
        )
        assertEquals(1, repo.getMemoriesOfAssistant(scope).size)
        assertEquals(1, result.added.size)
    }

    @Test
    fun `kind and importance ride the add`() = runBlocking {
        val result = apply(listOf(MemoryOp.Add("User wants short answers", kind = "preference", importance = 3)))
        val row = repo.getMemoriesOfAssistant(scope).single { it.id == result.added.single() }
        assertEquals("preference", memoryKindOf(row.tags))
        assertTrue(row.tags.orEmpty().contains("importance:high"))
    }

    @Test
    fun `an update changes only a row the extractor was shown and keeps the old text`() = runBlocking {
        val id = apply(listOf(MemoryOp.Add("User lives in Baku"))).added.single()
        val skipped = apply(listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")), offered = emptySet())
        assertTrue(skipped.updated.isEmpty())
        assertEquals("User lives in Baku", repo.getMemoriesOfAssistant(scope).single().content)

        val done = apply(listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")), offered = setOf(id))
        assertEquals(listOf(id), done.updated)
        assertEquals("User lives in Berlin", repo.getMemoriesOfAssistant(scope).single().content)
        assertTrue(repo.revisionsFor(id).any { it.content == "User lives in Baku" && it.reason == "conflict" })
    }

    @Test
    fun `journal ops are dropped without a journal`() = runBlocking {
        val result = apply(listOf(MemoryOp.Journal(type = "decision", content = "Will switch banks")))
        assertEquals(0, result.journal)
        assertTrue(result.isEmpty)
    }

    @Test
    fun `a batch sibling with a different number is not merged`() = runBlocking {
        // Plan 1.3 - "7" and "8" are shorter than every token the lexical overlap counts.
        val result = apply(
            listOf(
                MemoryOp.Add("User's gym class is at 7 on Mondays"),
                MemoryOp.Add("User's gym class is at 8 on Mondays"),
            ),
        )
        assertEquals(
            setOf("User's gym class is at 7 on Mondays", "User's gym class is at 8 on Mondays"),
            repo.getMemoriesOfAssistant(scope).map { it.content }.toSet(),
        )
        assertEquals(2, result.added.size)
    }

    @Test
    fun `an update that changes a date becomes an add and the old row is marked stale`() = runBlocking {
        // Plan 1.3 - keeping every anchor is still an update in place.
        val sister = apply(listOf(MemoryOp.Add("User's sister Nigar lives in Baku"))).added.single()
        val kept = apply(
            listOf(MemoryOp.Update(sister, "User's sister Nigar lives in Baku and teaches maths", reason = "update")),
            offered = setOf(sister),
        )
        assertEquals(listOf(sister), kept.updated)
        assertEquals("User's sister Nigar lives in Baku and teaches maths", repo.getMemoriesOfAssistant(scope).single().content)

        // A plain "update" from March 3 to March 5 may be a second appointment: overwriting lost the first.
        val old = apply(listOf(MemoryOp.Add("Dentist appointment March 3"))).added.single()
        val result = apply(listOf(MemoryOp.Update(old, "Dentist appointment March 5", reason = "update")), offered = setOf(old))

        val rows = repo.getMemoriesOfAssistant(scope).filter { it.id != sister }
        assertEquals(setOf("Dentist appointment March 3", "Dentist appointment March 5"), rows.map { it.content }.toSet())
        val new = rows.single { it.id != old }
        assertEquals(listOf(new.id), result.added)
        assertTrue(result.updated.isEmpty())
        assertTrue(isSuspectStale(rows.single { it.id == old }.tags))
        assertFalse(isSuspectStale(new.tags))
    }

    @Test
    fun `his fact and his sister's in one batch stay two rows, his first`() = runBlocking {
        apply(
            listOf(
                MemoryOp.Add("User lives in Lisbon.", slot = "owner.home_city"),
                MemoryOp.Add("User's sister lives in Lisbon.", slot = "sister.home_city"),
            ),
        )
        val rows = repo.getMemoriesOfAssistant(scope).associateBy { it.content }
        assertEquals(setOf("User lives in Lisbon.", "User's sister lives in Lisbon."), rows.keys)
        assertEquals("owner.home_city", memorySlotOf(rows.getValue("User lives in Lisbon.").tags))
        assertEquals("sister.home_city", memorySlotOf(rows.getValue("User's sister lives in Lisbon.").tags))
        assertTrue(rows.values.none { isSuspectStale(it.tags) })
    }

    @Test
    fun `his fact and his sister's in one batch stay two rows, hers first`() = runBlocking {
        apply(
            listOf(
                MemoryOp.Add("User's sister lives in Lisbon.", slot = "sister.home_city"),
                MemoryOp.Add("User lives in Lisbon.", slot = "owner.home_city", entities = listOf("Lisbon")),
            ),
        )
        val rows = repo.getMemoriesOfAssistant(scope).associateBy { it.content }
        assertEquals(setOf("User lives in Lisbon.", "User's sister lives in Lisbon."), rows.keys)
        val sister = rows.getValue("User's sister lives in Lisbon.")
        assertEquals("sister.home_city", memorySlotOf(sister.tags))
        assertTrue(repo.entitiesForMemory(sister.id).isEmpty())
        assertEquals("owner.home_city", memorySlotOf(rows.getValue("User lives in Lisbon.").tags))
    }

    @Test
    fun `a paraphrase dropped into its sibling leaves its marks behind`() = runBlocking {
        val result = apply(
            listOf(
                MemoryOp.Add("User's sister Nigar lives in Baku now"),
                MemoryOp.Add(
                    "User's sister Nigar lives in Baku",
                    slot = "nigar.home_city",
                    kind = "person",
                    eventDate = java.time.LocalDate.of(2026, 12, 3),
                    entities = listOf("Nigar"),
                ),
            ),
        )
        val row = repo.getMemoriesOfAssistant(scope).single()
        assertEquals("User's sister Nigar lives in Baku now", row.content)
        assertEquals(listOf(row.id), result.added)
        assertEquals(null, memorySlotOf(row.tags))
        assertEquals(null, memoryKindOf(row.tags))
        assertEquals(null, memoryEventDate(row.tags))
        assertTrue(repo.entitiesForMemory(row.id).isEmpty())
    }
}
