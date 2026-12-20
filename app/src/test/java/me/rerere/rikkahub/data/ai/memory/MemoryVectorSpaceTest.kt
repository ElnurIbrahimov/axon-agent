package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory vectors are keyed by the space they live in (provider, model, dimensions), a new memory
 * is embedded once, and readers that never rank get rows without their vectors.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryVectorSpaceTest {

    private lateinit var db: AppDatabase
    private val calls = mutableListOf<String>()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun target(key: String, legacy: String = "embed-model", size: Int = 2) = EmbeddingTarget(
        key = key,
        legacyKey = legacy,
        embed = { inputs ->
            calls += inputs
            inputs.map { FloatArray(size) { index -> if (index == 0) 1f else 0f } }
        },
    )

    private suspend fun row(content: String, model: String?, size: Int? = null, vector: FloatArray? = null): Int =
        db.memoryDao().insertMemory(
            MemoryEntity(
                assistantId = "a1",
                content = content,
                createdAt = 1L,
                updatedAt = 1L,
                embedding = (vector ?: size?.let { FloatArray(it) { 1f } })?.let(::encodeFloats),
                embeddingModel = model,
            ),
        ).toInt()

    @Test
    fun `the key names the provider and the dimensions, not only the model`() {
        val openAi = embeddingSpaceKey("text-embedding-3-small", "provider-1", null)
        assertNotEquals(openAi, embeddingSpaceKey("text-embedding-3-small", "provider-2", null))
        assertNotEquals(openAi, embeddingSpaceKey("text-embedding-3-small", "provider-1", "256"))
        assertEquals(openAi, embeddingSpaceKey("text-embedding-3-small", "provider-1", " "))
    }

    @Test
    fun `the same model name on another provider is embedded again`() = runBlocking {
        val id = row("User likes green tea", model = embeddingSpaceKey("embed-model", "provider-1", null), size = 2)
        val service = MemoryEmbeddingService(db.memoryDao()) { target(embeddingSpaceKey("embed-model", "provider-2", null)) }

        assertEquals(1, service.backfill(10))

        assertEquals(listOf("User likes green tea"), calls)
        assertEquals(embeddingSpaceKey("embed-model", "provider-2", null), db.memoryDao().getMemoryById(id)!!.embeddingModel)
    }

    @Test
    fun `older vectors of the same space are kept, checked by embedding one again`() = runBlocking {
        val key = embeddingSpaceKey("embed-model", "provider-1", null)
        // What this provider's model makes for any text here: (1, 0).
        val first = row("User likes green tea", model = "embed-model", vector = floatArrayOf(1f, 0f))
        val second = row("User lives in Baku", model = "embed-model", vector = floatArrayOf(1f, 0f))
        val otherSize = row("User has a cat", model = "embed-model", size = 3)
        val service = MemoryEmbeddingService(db.memoryDao()) { target(key) }

        service.backfill(1)

        // One check call, nothing paid twice; the pass then embeds the one of another size.
        assertEquals(listOf("User likes green tea", "User has a cat"), calls)
        assertEquals(key, db.memoryDao().getMemoryById(first)!!.embeddingModel)
        assertEquals(key, db.memoryDao().getMemoryById(second)!!.embeddingModel)
        assertEquals(key, db.memoryDao().getMemoryById(otherSize)!!.embeddingModel)
        assertTrue(db.memoryDao().getMemoriesNeedingEmbedding(key, 10).isEmpty())
    }

    @Test
    fun `older vectors another provider's model made under the same name are embedded again`() = runBlocking {
        val key = embeddingSpaceKey("embed-model", "provider-2", null)
        // Provider A's "embed-model" made (0, 1); provider B's makes (1, 0): the same size, another space.
        row("User likes green tea", model = "embed-model", vector = floatArrayOf(0f, 1f))
        val second = row("User lives in Baku", model = "embed-model", vector = floatArrayOf(0f, 1f))
        val service = MemoryEmbeddingService(db.memoryDao()) { target(key) }

        service.backfill(1)

        assertEquals(listOf("User likes green tea", "User lives in Baku"), calls)
        val stored = db.memoryDao().getMemoryById(second)!!
        assertEquals(key, stored.embeddingModel)
        assertEquals("its own vector, not provider A's relabelled", listOf(1f, 0f), decodeFloats(stored.embedding!!).toList())
    }

    @Test
    fun `a new memory is embedded once`() = runBlocking {
        val key = embeddingSpaceKey("embed-model", "provider-1", null)
        val service = MemoryEmbeddingService(db.memoryDao()) { target(key) }
        // The paraphrase check embeds the new text before the insert...
        service.embedText("User likes green tea")
        val id = row("User likes green tea", model = null, size = null)

        // ...and the insert's embed stores that vector without a second call.
        assertTrue(service.embedAndStore(id, "User likes green tea"))

        assertEquals(listOf("User likes green tea"), calls)
        val stored = db.memoryDao().getMemoryById(id)!!
        assertEquals(key, stored.embeddingModel)
        assertEquals(2, decodeFloats(stored.embedding!!).size)
    }

    @Test
    fun `readers that never rank get rows without their vectors`() = runBlocking {
        val id = row("User likes green tea", model = "k", size = 4)

        val rows = db.memoryDao().memoriesWithoutVectors("a1")

        assertEquals(listOf(id), rows.map { it.id })
        assertNull(rows.single().embedding)
        assertEquals("k", rows.single().embeddingModel)
        assertEquals("User likes green tea", rows.single().content)
        assertEquals(16, db.memoryDao().getByIds(listOf(id)).single().embedding!!.size)
    }

    @Test
    fun `ranking reads the pool once, with the current model's vectors only`() = runBlocking {
        val current = row("User likes green tea", model = "k", size = 4)
        val older = row("User lives in Baku", model = "old", size = 4)

        val rows = db.memoryDao().rankingRows("a1", "k", cap = 10).associateBy { it.id }

        assertEquals(16, rows.getValue(current).embedding!!.size)
        assertNull(rows.getValue(older).embedding)
        assertEquals("old", rows.getValue(older).embeddingModel)
    }

    @Test
    fun `a pool past the cap reads the vectors of its pinned and newest rows only`() = runBlocking {
        suspend fun add(content: String, updatedAt: Long, pinned: Boolean = false): Int =
            db.memoryDao().insertMemory(
                MemoryEntity(
                    assistantId = "a1", content = content, createdAt = 1L, updatedAt = updatedAt, pinned = pinned,
                    embedding = encodeFloats(floatArrayOf(1f, 0f)), embeddingModel = "k",
                ),
            ).toInt()
        val oldest = add("User likes green tea", updatedAt = 10)
        val pinnedOld = add("User's sister is Nigar", updatedAt = 5, pinned = true)
        val middle = add("User lives in Baku", updatedAt = 20)
        val newest = add("User plays the oud", updatedAt = 30)

        val rows = db.memoryDao().rankingRows("a1", "k", cap = 2).associateBy { it.id }

        // Every row comes back (a row past the cap still ranks by its words), two with vectors.
        assertEquals(setOf(oldest, pinnedOld, middle, newest), rows.keys)
        assertEquals(setOf(pinnedOld, newest), rows.values.filter { it.embedding != null }.map { it.id }.toSet())
    }

    @Test
    fun `a row never edited ranks by when it was written`() = runBlocking {
        // updated_at is NULL on a row nobody edited: the cap reads its created_at, as recall does.
        suspend fun add(content: String, createdAt: Long, updatedAt: Long?): Int =
            db.memoryDao().insertMemory(
                MemoryEntity(
                    assistantId = "a1", content = content, createdAt = createdAt, updatedAt = updatedAt,
                    embedding = encodeFloats(floatArrayOf(1f, 0f)), embeddingModel = "k",
                ),
            ).toInt()
        val editedLongAgo = add("User likes green tea", createdAt = 1, updatedAt = 3)
        val writtenLater = add("User lives in Baku", createdAt = 5, updatedAt = null)

        val rows = db.memoryDao().rankingRows("a1", "k", cap = 1).associateBy { it.id }

        assertEquals(setOf(writtenLater), rows.values.filter { it.embedding != null }.map { it.id }.toSet())
        assertNull(rows.getValue(editedLongAgo).embedding)
    }

    @Test
    fun `recall reads the current model's vectors only, and the same rows at its cap every time`() = runBlocking {
        // Three rows of one age: the cap keeps the newest ids, whatever order the table holds them in.
        row("User likes green tea", model = "k", size = 2)
        val older = row("User lives in Baku", model = "old", size = 2)
        val newest = row("User has a cat", model = "k", size = 2)

        val scan = db.memoryDao().recallScan("a1", model = "k", limit = 2)

        assertEquals(listOf(newest, older), scan.map { it.id })
        assertNull("another model's vector is not read", scan.first { it.id == older }.embedding)
        assertEquals(8, scan.first { it.id == newest }.embedding!!.size)
        assertTrue("no model, no vector", db.memoryDao().recallScan("a1", model = null, limit = 5).all { it.embedding == null })
    }

    @Test
    fun `a failing check of older vectors shows on the memory page and makes no batch calls, this pass or the next`() = runBlocking {
        val key = embeddingSpaceKey("embed-model", "provider-1", null)
        row("User likes green tea", model = "embed-model", vector = floatArrayOf(1f, 0f))
        row("User has a cat", model = null)
        EmbeddingHealth.succeeded()
        var embedCalls = 0
        val sent = mutableListOf<List<String>>()
        val service = MemoryEmbeddingService(db.memoryDao()) {
            EmbeddingTarget(key = key, legacyKey = "embed-model", embed = { inputs ->
                embedCalls++
                sent.add(inputs)
                throw me.rerere.ai.util.HttpException("provider answered 401", 401)
            })
        }
        try {
            val outcome = service.backfillDetailed(10)

            assertTrue(outcome is EmbeddingGateway.BackfillOutcome.CallFailed)
            assertEquals("the check only: the batch would fail the same way", 1, embedCalls)
            assertTrue(EmbeddingHealth.lastFailure.value.orEmpty(), EmbeddingHealth.lastFailure.value.orEmpty().contains("401"))
            // A rejected key is the provider's, not the row's: the next pass checks again, no batch.
            assertTrue(service.backfillDetailed(10) is EmbeddingGateway.BackfillOutcome.CallFailed)
            assertEquals("the check again, not the batch", listOf(listOf("User likes green tea"), listOf("User likes green tea")), sent)
        } finally {
            EmbeddingHealth.succeeded()
        }
    }

    @Test
    fun `a check row the provider refuses does not keep new memories from their vectors`() = runBlocking {
        val key = embeddingSpaceKey("embed-model", "provider-1", null)
        val refusedText = "A text the provider will not embed"
        val refusedRow = row(refusedText, model = "embed-model", vector = floatArrayOf(1f, 0f))
        val newRow = row("User has a cat", model = null)
        val service = MemoryEmbeddingService(db.memoryDao()) {
            EmbeddingTarget(key = key, legacyKey = "embed-model", embed = { inputs ->
                if (refusedText in inputs) throw me.rerere.ai.util.HttpException("400: input rejected", 400)
                inputs.map { floatArrayOf(1f, 0f) }
            })
        }
        try {
            // The check fails on that row: the pass ends there (the batch would likely fail the same way)...
            assertTrue(service.backfillDetailed(10) is EmbeddingGateway.BackfillOutcome.CallFailed)
            // ...and the next pass runs the batch, which refuses that one row on its own.
            service.backfillDetailed(10)

            assertEquals(key, db.memoryDao().getMemoryById(newRow)!!.embeddingModel)
            assertEquals(embedRefusedMarker(key), db.memoryDao().getMemoryById(refusedRow)!!.embeddingModel)
        } finally {
            EmbeddingHealth.succeeded()
        }
    }

    @Test
    fun `only a refusal of the text itself counts as the row's`() {
        fun http(code: Int) = me.rerere.ai.util.HttpException("Failed to generate embedding: $code", code)
        assertTrue(refusesThisInput(http(400)))
        assertTrue(refusesThisInput(http(413)))
        listOf(401, 403, 404, 408, 429, 500, 503).forEach { assertFalse("$it is the provider's", refusesThisInput(http(it))) }
        assertFalse(refusesThisInput(java.net.SocketTimeoutException("timeout")))
        assertFalse("Google's answer to a bad key", refusesThisInput(me.rerere.ai.util.HttpException("Failed to generate embedding: 400 API key not valid", 400)))
    }
}
