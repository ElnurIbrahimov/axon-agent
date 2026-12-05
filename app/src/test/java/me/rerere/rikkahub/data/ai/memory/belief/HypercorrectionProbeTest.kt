package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.IMPORTANCE_HIGH
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.ai.memory.memoryImportanceOf
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.model.AssistantMemory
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
 * Plan 1.6 - a correction of a memory Axon was sure of is probed again: recall with his correcting
 * words must bring the corrected row up and no row still saying the old thing. A failure pins the
 * row (at most five such pins) or raises its importance.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HypercorrectionProbeTest {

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

    private fun row(id: Int, text: String, pinned: Boolean = false) = AssistantMemory(id = id, content = text, pinned = pinned)

    private val corrected = row(1, "User lives in Berlin")
    private val wrong = "User lives in Baku"

    @Test
    fun `pass needs the corrected row in the top five`() {
        assertTrue(HypercorrectionProbe.judge(1, corrected.content, wrong, listOf(row(2, "User likes green tea"), corrected)))
        val five = (2..6).map { row(it, "User cooks dish number $it on weekends") }
        assertFalse(HypercorrectionProbe.judge(1, corrected.content, wrong, five + corrected))
        // Pinned rows of others ride every prompt; they do not take its place.
        val pinned = (2..6).map { row(it, "Pinned fact number $it", pinned = true) }
        assertTrue(HypercorrectionProbe.judge(1, corrected.content, wrong, pinned + corrected))
    }

    @Test
    fun `a live row still saying the old value fails the probe`() {
        assertFalse(HypercorrectionProbe.judge(1, corrected.content, wrong, listOf(corrected, row(5, "User is living in Baku"))))
        // His sister's Baku is another fact.
        assertTrue(HypercorrectionProbe.judge(1, corrected.content, wrong, listOf(corrected, row(6, "User's sister lives in Baku"))))
        // Without the old text only the rank is judged.
        assertTrue(HypercorrectionProbe.judge(1, corrected.content, null, listOf(row(5, "User is living in Baku"), corrected)))
    }

    private suspend fun dueBelief(id: Int, now: Long, meta: String? = null): MemoryBeliefEntity {
        val row = MemoryBeliefEntity(
            memoryId = id,
            sourceType = "said",
            conf0 = 0.85,
            confidence = 0.85,
            hyperStage = 1,
            hyperDueAt = now - 1,
            metaJson = meta,
            createdAt = now,
            updatedAt = now,
        )
        db.beliefDao().upsertBelief(row)
        return row
    }

    // The probe needs the meaning arm (an embedding model); the in-memory repository has none.
    private fun probe(recall: suspend (String, String) -> List<AssistantMemory>) =
        HypercorrectionProbe(repo, repo.beliefs!!, db.beliefDao(), db.memoryDao(), recall, meaningReaches = { _, _ -> true })

    private suspend fun probePinned(index: Int, now: Long): Int {
        val other = repo.addMemory(scope, "Pinned earlier fact number $index").id
        repo.setPinned(other, true)
        db.beliefDao().upsertBelief(
            MemoryBeliefEntity(
                memoryId = other, sourceType = "said", conf0 = 0.85, confidence = 0.85,
                metaJson = BeliefMeta.with(null, BeliefMeta.HYPER_PIN, JsonPrimitive(now)),
                createdAt = now, updatedAt = now,
            ),
        )
        return other
    }

    @Test
    fun `a failed probe pins the row and records the pin`() = runBlocking {
        val id = repo.addMemory(scope, "User lives in Berlin").id
        val now = System.currentTimeMillis()
        val due = dueBelief(id, now, meta = """{"hyper_cue":"No, I live in Berlin now"}""")
        var cueSeen: String? = null
        val night = probe { _, cue -> cueSeen = cue; emptyList() }.check(listOf(due), now)

        assertEquals(1, night.failed)
        assertEquals("No, I live in Berlin now", cueSeen)
        assertTrue(repo.getByIds(listOf(id)).single().pinned)
        val belief = db.beliefDao().getBelief(id)!!
        assertTrue(BeliefMeta.has(belief.metaJson, BeliefMeta.HYPER_PIN))
        // The cue the ledger stored survives the pin note.
        assertEquals("No, I live in Berlin now", BeliefLedger.hyperCueOf(belief.metaJson))
    }

    @Test
    fun `with five probe pins taken a failure raises importance instead`() = runBlocking {
        val now = System.currentTimeMillis()
        repeat(HypercorrectionProbe.MAX_PINS) { index -> probePinned(index, now) }
        val id = repo.addMemory(scope, "User lives in Berlin").id
        val night = probe { _, _ -> emptyList() }.check(listOf(dueBelief(id, now)), now)

        assertEquals(1, night.failed)
        val stored = repo.getByIds(listOf(id)).single()
        assertFalse(stored.pinned)
        assertEquals(IMPORTANCE_HIGH, memoryImportanceOf(stored.tags))
    }

    @Test
    fun `a pass leaves the row as it is and moves to the second probe`() = runBlocking {
        val id = repo.addMemory(scope, "User lives in Berlin").id
        val now = System.currentTimeMillis()
        val night = probe { _, _ -> repo.getByIds(listOf(id)) }.check(listOf(dueBelief(id, now)), now)

        assertEquals(1, night.passed)
        assertFalse(repo.getByIds(listOf(id)).single().pinned)
        assertEquals(2, db.beliefDao().getBelief(id)!!.hyperStage)
    }

    @Test
    fun `a pin he removed frees its place`() = runBlocking {
        val now = System.currentTimeMillis()
        val pins = (0 until HypercorrectionProbe.MAX_PINS).map { index -> probePinned(index, now) }
        // He unpinned one of them; its HYPER_PIN note stays in meta_json.
        repo.setPinned(pins.first(), false)
        val id = repo.addMemory(scope, "User lives in Berlin").id

        val night = probe { _, _ -> emptyList() }.check(listOf(dueBelief(id, now)), now)

        assertEquals(1, night.failed)
        assertTrue(repo.getByIds(listOf(id)).single().pinned)
    }

    @Test
    fun `no probe without an embedding model`() = runBlocking {
        val id = repo.addMemory(scope, "User lives in Berlin").id
        val now = System.currentTimeMillis()
        var recalled = false
        val blind = HypercorrectionProbe(repo, repo.beliefs!!, db.beliefDao(), db.memoryDao(), { _, _ -> recalled = true; emptyList() })

        val night = blind.check(listOf(dueBelief(id, now)), now)

        // Words alone may miss his correcting message: no verdict, nothing pinned, tried again later.
        assertEquals(HyperNight(checked = 0, passed = 0, failed = 0), night)
        assertFalse(recalled)
        assertFalse(repo.getByIds(listOf(id)).single().pinned)
        assertEquals(1, db.beliefDao().getBelief(id)!!.hyperStage)
    }

    @Test
    fun `no probe while the row's vector is from an older model`() = runBlocking {
        val gateway = object : EmbeddingGateway {
            override fun enqueue(memoryId: Int, content: String) = Unit
            override suspend fun embedText(text: String): FloatArray = floatArrayOf(1f, 0f)
            override suspend fun backfill(batchSize: Int): Int = 0
            override suspend fun currentModelId(): String = "new-model"
        }
        val embedded = MemoryRepository(db.memoryDao(), embeddingService = gateway, database = db)
        val id = embedded.addMemory(scope, "User lives in Berlin").id
        // He switched the embedding model; the backfill has not reached this row yet.
        db.memoryDao().updateEmbedding(id, encodeFloats(floatArrayOf(1f, 0f)), "old-model")
        val now = System.currentTimeMillis()
        var recalls = 0
        val probe = HypercorrectionProbe(embedded, embedded.beliefs!!, db.beliefDao(), db.memoryDao(), { _, _ -> recalls++; emptyList() })

        assertEquals(HyperNight(checked = 0, passed = 0, failed = 0), probe.check(listOf(dueBelief(id, now)), now))
        assertEquals(0, recalls)

        // Once the row has a vector of the current model, the probe runs.
        db.memoryDao().updateEmbedding(id, encodeFloats(floatArrayOf(1f, 0f)), "new-model")
        assertEquals(1, probe.check(listOf(dueBelief(id, now)), now).checked)
        assertEquals(1, recalls)
    }

    @Test
    fun `a probe recall by meaning cannot reach is not due again the next night`() = runBlocking {
        // A row the embedding provider refused never gets a vector: its probe must not stay the
        // most overdue and take one of the five slots every night.
        val id = repo.addMemory(scope, "User lives in Berlin").id
        val now = System.currentTimeMillis()
        var recalls = 0
        val probe = HypercorrectionProbe(
            repo, repo.beliefs!!, db.beliefDao(), db.memoryDao(), { _, _ -> recalls++; emptyList() },
            meaningReaches = { _, _ -> false },
        )

        assertEquals(HyperNight(checked = 0, passed = 0, failed = 0), probe.check(listOf(dueBelief(id, now)), now))

        val nextNight = now + 23 * 60 * 60 * 1000L
        assertTrue("not due the next night", repo.beliefs!!.dueHypercorrections(nextNight, 5).none { it.memoryId == id })
        val belief = db.beliefDao().getBelief(id)!!
        assertEquals("no verdict: the stage stays", 1, belief.hyperStage)
        assertEquals("pushed by its normal retry day", now + BeliefLedger.HYPER_FIRST_PROBE_MS, belief.hyperDueAt)
        assertFalse("never a pin for it", repo.getByIds(listOf(id)).single().pinned)
        assertEquals(0, recalls)
    }

    @Test
    fun `at most five probes a night`() = runBlocking {
        val now = System.currentTimeMillis()
        val due = (1..7).map { index ->
            val id = repo.addMemory(scope, "User fact number $index about Berlin").id
            dueBelief(id, now)
        }
        val night = probe { _, _ -> emptyList() }.check(due, now)
        assertEquals(HypercorrectionProbe.MAX_PER_NIGHT, night.checked)
    }
}
