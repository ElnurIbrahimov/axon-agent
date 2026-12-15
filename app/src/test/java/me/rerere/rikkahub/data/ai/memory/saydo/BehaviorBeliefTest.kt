package me.rerere.rikkahub.data.ai.memory.saydo

import android.app.Application
import androidx.room.Room
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.ARCHIVE_EXEMPT_KINDS
import me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND
import me.rerere.rikkahub.data.ai.memory.MEMORY_KINDS
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.chat.profileExcludes
import me.rerere.rikkahub.utils.JsonInstant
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

/** Memory plan 2.2 - habits from what he did: the 5-vote, 0.70 bar, the wording, and a habit that ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BehaviorBeliefTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var beliefs: BehaviorBeliefs
    private val zone = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 11, 20, 12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
        beliefs = BehaviorBeliefs(db.behaviorDao(), repo, zone)
    }

    @After
    fun tearDown() = db.close()

    /** A regenerate on [node] where he kept a reply of [keptLen] over one of [rejectedLen]. */
    private suspend fun regen(node: String, keptLen: Int, rejectedLen: Int, atMs: Long, chatType: String = ChatTypes.RESEARCH, keptId: String = "a") {
        val features = PairFeatures(
            kept = ReplyFeatures(len = keptLen, lang = "en"),
            rejected = listOf(ReplyFeatures(len = rejectedLen, lang = "en")),
            userLang = "en",
            chatType = chatType,
        )
        db.behaviorDao().insert(
            BehaviorEventEntity(
                dedupeKey = "regen:$node:$keptId",
                kind = SayDoKinds.REGEN_PAIR,
                atMs = atMs,
                sourceConversationId = "c1",
                chatType = chatType,
                subject = node,
                featuresJson = JsonInstant.encodeToString(PairFeatures.serializer(), features),
            ),
        )
    }

    private suspend fun shorter(node: String, atMs: Long, chatType: String = ChatTypes.RESEARCH, keptId: String = "a") =
        regen(node, 100, 400, atMs, chatType, keptId)

    private suspend fun longer(node: String, atMs: Long, chatType: String = ChatTypes.RESEARCH, keptId: String = "a") =
        regen(node, 400, 100, atMs, chatType, keptId)

    private suspend fun habits() = repo.getGlobalMemories().filter { memoryKindOf(it.tags) == BEHAVIOR_KIND }

    @Test
    fun `four of five is written and three of five is not`() = runBlocking {
        (1..4).forEach { shorter("r$it", now - it * DAY) }
        longer("r5", now - 5 * DAY)
        (1..3).forEach { shorter("k$it", now - it * DAY, ChatTypes.CODE) }
        (4..5).forEach { longer("k$it", now - it * DAY, ChatTypes.CODE) }

        assertEquals(1, beliefs.update(now))

        val habit = habits().single()
        assertEquals("In research chats the user keeps the shorter reply (4 of 5, Nov).", habit.content)
        val belief = db.beliefDao().getBelief(habit.id)!!
        assertEquals("reply_length@research", belief.dimension)
        assertEquals(4, belief.didK)
        assertEquals(5, belief.didN)
        assertEquals(BeliefSource.DID.wire, belief.sourceType)
        assertEquals(5.0 / 7.0, belief.confidence, 0.001)
        assertEquals(BehaviorDimensions.SHORTER, BeliefLedger.behaviorDirectionOf(belief.metaJson))
    }

    @Test
    fun `the habit reads as a plain sentence with its counts and months`() = runBlocking {
        shorter("r1", now - 56 * DAY)
        shorter("r2", now - 40 * DAY)
        (3..8).forEach { shorter("r$it", now - it * DAY) }
        longer("r9", now - 30 * DAY)
        longer("r10", now - 2 * DAY)

        beliefs.update(now)

        assertEquals(
            listOf("In research chats the user keeps the shorter reply (8 of 10, Sep–Nov)."),
            habits().map { it.content },
        )
    }

    @Test
    fun `a reversal says the habit no longer holds and the new one is its own row`() = runBlocking {
        (1..5).forEach { shorter("r$it", now - 10 * DAY + it * HOUR) }
        beliefs.update(now)
        val old = habits().single()

        // He went back to the same answers and kept the longer version each time, and three more.
        (1..5).forEach { longer("r$it", now - 2 * DAY + it * HOUR, keptId = "b") }
        (6..8).forEach { longer("r$it", now - DAY + it * HOUR) }
        assertEquals(2, beliefs.update(now + HOUR))

        val reworded = repo.getByIds(listOf(old.id)).single()
        assertEquals("No longer true: in research chats the user keeps the shorter reply (now 0 of 8, Nov).", reworded.content)
        assertTrue(repo.revisionsFor(old.id).any { it.reason == "update" })
        val belief = db.beliefDao().getBelief(old.id)!!
        assertEquals(false, BeliefLedger.behaviorHoldsOf(belief.metaJson))
        assertTrue(belief.confidence <= 0.30)
        assertTrue(
            habits().any { it.id != old.id && it.content == "In research chats the user keeps the longer reply (8 of 8, Nov)." },
        )
    }

    @Test
    fun `a habit he deleted is not written again once the bin has emptied`() = runBlocking {
        (1..5).forEach { shorter("r$it", now - it * DAY) }
        beliefs.update(now)
        val habit = habits().single()
        // A later memory, so the orphan prune knows the habit's id is not a newer one.
        repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "User likes green tea")
        assertTrue(repo.deleteMemory(habit.id))
        beliefs.update(now + HOUR)

        // Thirty days on: the bin empties and the daily upkeep prunes beliefs of memories gone for good.
        repo.pruneTrash(System.currentTimeMillis() + MemoryRepository.TRASH_KEEP_MS + DAY)
        repo.pruneBeliefOrphans()
        val later = now + 31 * DAY
        (6..10).forEach { shorter("s$it", later - it * HOUR) }
        beliefs.update(later)

        assertTrue("a deleted habit stays deleted", habits().isEmpty())
    }

    @Test
    fun `a deleted habit he brings back from the bin is his again`() = runBlocking {
        (1..5).forEach { shorter("r$it", now - it * DAY) }
        beliefs.update(now)
        assertTrue(repo.deleteMemory(habits().single().id))
        beliefs.update(now + HOUR)

        val restored = repo.restoreFromTrash(repo.recentlyDeleted(MemoryRepository.GLOBAL_MEMORY_ID).single().id)!!
        beliefs.update(now + 2 * HOUR)

        val belief = db.beliefDao().getBelief(restored.id)!!
        assertFalse(me.rerere.rikkahub.data.ai.memory.belief.isHabitDismissed(belief))
        assertFalse(belief.quiet)
    }

    @Test
    fun `behavior is an internal kind`() {
        assertFalse(BEHAVIOR_KIND in MEMORY_KINDS)
        assertEquals(BEHAVIOR_KIND, memoryKindOf("kind:behavior,research"))
        assertTrue(BEHAVIOR_KIND in ARCHIVE_EXEMPT_KINDS)
        assertTrue(profileExcludes("kind:behavior"))
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
        const val DAY = 24 * HOUR
    }
}
