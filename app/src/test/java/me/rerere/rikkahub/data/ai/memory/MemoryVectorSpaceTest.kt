package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.After
import org.junit.Assert.assertEquals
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
}
