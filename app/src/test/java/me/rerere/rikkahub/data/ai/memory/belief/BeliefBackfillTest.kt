package me.rerere.rikkahub.data.ai.memory.belief

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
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

/** Plan 1.4 - memories written before beliefs existed get a default belief from their tags, once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BeliefBackfillTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun memory(
        content: String,
        tags: String? = null,
        pinned: Boolean = false,
        reviewedAt: Long? = null,
        scope: String = "a1",
    ): Int = db.memoryDao().insertMemory(
        MemoryEntity(assistantId = scope, content = content, tags = tags, pinned = pinned, reviewedAt = reviewedAt, createdAt = 1L),
    ).toInt()

    @Test
    fun `defaults follow the tags, and a hedge in the text caps them`() {
        fun of(tags: String? = null, pinned: Boolean = false, reviewedAt: Long? = null, content: String = "User lives in Baku") =
            BeliefDefaults.of(1, tags, pinned, reviewedAt, content)

        assertEquals(BeliefSource.INFERRED to 0.50, of(tags = "kind:insight").let { it.source to it.conf0 })
        assertEquals(BeliefSource.ADVICE to 0.70, of(tags = "work,source:assistant").let { it.source to it.conf0 })
        assertEquals(BeliefSource.OWNER to 0.90, of(pinned = true).let { it.source to it.conf0 })
        assertEquals(BeliefSource.SAID to 0.85, of(reviewedAt = 5L).let { it.source to it.conf0 })
        assertEquals(BeliefSource.SAID to 0.70, of().let { it.source to it.conf0 })

        val weak = of(pinned = true, content = "I think the dentist is on Tuesday")
        assertEquals(0.55, weak.conf0, EPS)
        assertEquals("I think", weak.hedge)
        val strong = of(reviewedAt = 5L, content = "Bəlkə martda köçəcəm")
        assertEquals(0.40, strong.conf0, EPS)
        assertEquals("Bəlkə", strong.hedge)
        // A cap never raises: an insight stays at 0.50 under a weak hedge.
        assertEquals(0.50, of(tags = "kind:insight", content = "Наверное, он врач").conf0, EPS)

        val view = of()
        assertTrue(view.defaulted)
        assertFalse(view.backfilled)
        assertEquals(view.conf0, view.confidence, EPS)
    }

    @Test
    fun `the backfill writes one default belief per memory and is idempotent`() = runBlocking {
        val insight = memory("About Kamran, overall: a careful engineer", tags = "kind:insight")
        val advice = memory("Try the 10-minute walk after lunch", tags = "source:assistant")
        val pinned = memory("User's blood type is A+", pinned = true)
        val reviewed = memory("User works at a bank", reviewedAt = 5L)
        val plain = memory("User likes green tea")
        val hedged = memory("User might move to Berlin")
        val archived = memory("User once owned a cat", tags = "archived")
        val profile = memory("About the user: ...", scope = "profile:a1")
        val owned = memory("User's sister is Nigar")
        val ledger = BeliefLedger(db.beliefDao()) { 1L }
        ledger.recordNew(owned, Provenance(BeliefSource.OWNER))

        val written = BeliefBackfill.run(db.beliefDao(), db.memoryDao(), nowMs = 100L)

        assertEquals(6, written)
        val dao = db.beliefDao()
        assertEquals("inferred" to 0.50, dao.getBelief(insight)!!.let { it.sourceType to it.conf0 })
        assertEquals("advice" to 0.70, dao.getBelief(advice)!!.let { it.sourceType to it.conf0 })
        assertEquals("owner" to 0.90, dao.getBelief(pinned)!!.let { it.sourceType to it.conf0 })
        assertEquals("said" to 0.85, dao.getBelief(reviewed)!!.let { it.sourceType to it.conf0 })
        assertEquals("said" to 0.70, dao.getBelief(plain)!!.let { it.sourceType to it.conf0 })
        val hedgedRow = dao.getBelief(hedged)!!
        assertEquals(0.40, hedgedRow.conf0, EPS)
        assertEquals(0.40, hedgedRow.confidence, EPS)
        assertEquals("might", hedgedRow.hedge)
        assertTrue(hedgedRow.backfilled)
        assertEquals(100L, hedgedRow.createdAt)
        assertNull("archived rows are skipped", dao.getBelief(archived))
        assertNull("the profile row is skipped", dao.getBelief(profile))
        assertEquals("an existing belief is never overwritten", 0.95, dao.getBelief(owned)!!.conf0, EPS)
        assertFalse(dao.getBelief(owned)!!.backfilled)

        assertEquals(0, BeliefBackfill.run(db.beliefDao(), db.memoryDao(), nowMs = 200L))
        assertEquals(100L, dao.getBelief(plain)!!.updatedAt)
    }

    @Test
    fun `a backfilled belief counts evidence the memory already has`() = runBlocking {
        val id = memory("User likes green tea")
        db.beliefDao().insertEvidence(
            MemoryEvidenceEntity(
                memoryId = id,
                polarity = 1,
                channel = EvidenceChannel.SAID,
                independenceKey = EvidenceKeys.said("c2"),
                weight = EvidenceWeights.SAID_AGAIN,
                atMs = 1L,
            ),
        )

        assertEquals(1, BeliefBackfill.run(db.beliefDao(), db.memoryDao(), nowMs = 100L))

        val row = db.beliefDao().getBelief(id)!!
        assertEquals(0.70, row.conf0, EPS)
        assertEquals(1, row.support)
        // 0.70 said once more in another chat (+0.7).
        assertEquals(0.825, row.confidence, 0.001)
    }

    private companion object {
        const val EPS = 1e-9
    }
}
