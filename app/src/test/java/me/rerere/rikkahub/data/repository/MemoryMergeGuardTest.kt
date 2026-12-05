package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 1.3 - the merge guard on a real store (in-memory Room): two memories that differ in a date,
 * number, name or negation are never merged, and a scan reports them instead of hiding them.
 * Every text embeds to the same vector, so cosine is 1.0 and only the guards decide. Before the
 * guard, "March 3" and "March 5" looked identical (tokens shorter than 3 characters are dropped).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryMergeGuardTest {

    private class SameVectorGateway : EmbeddingGateway {
        override fun enqueue(memoryId: Int, content: String) = Unit
        override suspend fun embedText(text: String): FloatArray = VECTOR
        override suspend fun backfill(batchSize: Int): Int = 0
        override suspend fun currentModelId(): String = MODEL
    }

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), embeddingService = SameVectorGateway(), database = db)
    }

    @After
    fun tearDown() = db.close()

    /** A stored row with its vector, as the embedding worker leaves it. */
    private suspend fun stored(scope: String, content: String): Int {
        val id = repo.addMemory(scope, content).id
        db.memoryDao().updateEmbedding(id, encodeFloats(VECTOR), MODEL)
        return id
    }

    private suspend fun contents(scope: String) = repo.getMemoriesOfAssistant(scope).map { it.content }.toSet()

    @Test
    fun `a paraphrase differing only in its day is saved as its own row`() = runBlocking {
        val pairs = listOf(
            "Dentist appointment March 3" to "Dentist appointment March 5",
            "Стоматолог 3 марта" to "Стоматолог 5 марта",
            "Stomatoloq 3 mart" to "Stomatoloq 5 mart",
            "Orchard v0.78 is the best run" to "Orchard v0.80 is the best run",
        )
        pairs.forEachIndexed { index, (old, new) ->
            val scope = "s$index"
            val first = stored(scope, old)

            val saved = repo.reconcileExtracted(scope, new)

            assertNotEquals("$new was dropped as a duplicate of $old", first, saved.id)
            assertEquals(setOf(old, new), contents(scope))
        }
    }

    @Test
    fun `the append branch never glues two dates`() = runBlocking {
        val scope = "a1"
        stored(scope, "Dentist appointment on March 3 at the clinic downtown")

        // Shorter, with two new words ("after", "lunch"): this used to be appended to the stored row.
        repo.reconcileExtracted(scope, "Dentist appointment March 5 after lunch")

        val rows = contents(scope)
        assertFalse("two days glued into one row: $rows", rows.any { "March 3" in it && "March 5" in it })
        assertEquals(setOf("Dentist appointment on March 3 at the clinic downtown", "Dentist appointment March 5 after lunch"), rows)
    }

    @Test
    fun `a shorter paraphrase that adds a time is not dropped as a duplicate`() = runBlocking {
        val scope = "a1"
        stored(scope, "Dentist appointment on March 3 at the clinic downtown")

        // "at 10" has no word of 3+ letters, so the novelty count never saw it.
        repo.reconcileExtracted(scope, "Dentist appointment March 3 at 10")

        assertEquals(
            setOf("Dentist appointment on March 3 at the clinic downtown", "Dentist appointment March 3 at 10"),
            contents(scope),
        )
    }

    @Test
    fun `duplicate suggestions skip a pair that differs in its day`() = runBlocking {
        stored("dates", "Dentist appointment March 3")
        stored("dates", "Dentist appointment March 5")
        // Control: a real duplicate is still offered.
        stored("coffee", "User really loves coffee and drinks it every morning")
        stored("coffee", "User loves coffee")

        assertEquals(emptyList<DuplicateSuggestion>(), repo.suggestDuplicates("dates"))
        assertEquals(1, repo.suggestDuplicates("coffee")!!.size)
    }

    @Test
    fun `the conflict scan reports a same-subject pair that differs in its day`() = runBlocking {
        stored("a1", "Dentist appointment March 3")
        stored("a1", "Dentist appointment March 5")

        val conflict = repo.findSuspectedConflicts("a1")!!.single()

        assertEquals(
            setOf("Dentist appointment March 3", "Dentist appointment March 5"),
            setOf(conflict.older.content, conflict.newer.content),
        )
    }

    private companion object {
        const val MODEL = "test-model"
        val VECTOR = floatArrayOf(1f, 0f)
    }
}
