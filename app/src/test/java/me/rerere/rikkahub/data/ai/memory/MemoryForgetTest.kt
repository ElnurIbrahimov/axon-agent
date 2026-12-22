package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryTrashReason
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Deleting a memory takes its copies with it: the "About the user" profile, the nightly summaries
 * written from it, and what compaction would save again from an old chat. Real in-memory database.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryForgetTest {

    /** Every text sent off to be embedded: the only call to a model the repository can start. */
    private val embedded = CopyOnWriteArrayList<String>()
    private val gateway = object : EmbeddingGateway {
        override fun enqueue(memoryId: Int, content: String) {
            embedded += content
        }
        override suspend fun embedText(text: String): FloatArray? = null
        override suspend fun backfill(batchSize: Int): Int = 0
        override suspend fun currentModelId(): String? = null
    }

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = "a1"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), embeddingService = gateway, database = db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun profile(): String? = repo.getUserProfile(scope)?.content

    private suspend fun add(text: String): AssistantMemory = repo.addMemory(scope, text)

    // ---- the profile ----

    @Test
    fun `a deleted memory leaves the profile at once, with no model call`() = runBlocking {
        add("User lives in Baku")
        val munich = add("User is moving to Munich")
        repo.setUserProfile(scope, "Lives in Baku. Is moving to Munich. Likes tea.")
        val sent = embedded.size

        assertTrue(repo.deleteMemory(munich.id))

        assertEquals("Lives in Baku. Likes tea.", profile())
        assertEquals("nothing was sent off to be embedded", sent, embedded.size)
        assertEquals("forget", repo.revisionsFor(repo.getUserProfile(scope)!!.id).first().reason)
        assertNotNull(repo.profileForgotAt(scope))
        assertNull("another pool's profile lost nothing", repo.profileForgotAt("a2"))
    }

    @Test
    fun `deleting from the memory tool and several at once do the same`() = runBlocking {
        val munich = add("User is moving to Munich")
        val violin = add("User plays the violin")
        add("User lives in Baku")
        repo.setUserProfile(scope, "Lives in Baku. Is moving to Munich. Plays the violin.")

        // The tool passes its own pool.
        repo.deleteMemory(munich.id, scopeId = scope)
        repo.deleteMemory(violin.id)

        assertEquals("Lives in Baku.", profile())
    }

    @Test
    fun `what a memory that is left still says stays in the profile`() = runBlocking {
        add("User lives in Berlin with two cats")
        val both = add("User lives in Berlin and is moving to Munich")
        repo.setUserProfile(scope, "Lives in Berlin. Is moving to Munich.")

        repo.deleteMemory(both.id)

        assertEquals("Lives in Berlin.", profile())
    }

    @Test
    fun `a merge and an unrelated delete leave the profile alone`() = runBlocking {
        val first = add("User is moving to Munich")
        val second = add("User is moving to Munich in autumn")
        val tea = add("User likes green tea")
        val text = "Is moving to Munich."
        repo.setUserProfile(scope, text)

        assertTrue(repo.mergeDuplicate(removeId = first.id, keepId = second.id, scopeId = scope))
        repo.deleteMemory(tea.id)

        assertEquals(text, profile())
        assertNull(repo.profileForgotAt(scope))
    }

    @Test
    fun `a profile that said nothing else is gone, and the chats are told when`() = runBlocking {
        val munich = add("User is moving to Munich")
        repo.setUserProfile(scope, "Moving to Munich.")
        val before = System.currentTimeMillis()

        repo.deleteMemory(munich.id)

        assertNull(profile())
        assertTrue(repo.profileForgotAt(scope)!! >= before)
    }

    @Test
    fun `Undo brings the profile's sentence back and nothing counts as deleted`() = runBlocking {
        add("User lives in Baku")
        val munich = add("User is moving to Munich")
        val text = "Lives in Baku. Is moving to Munich."
        repo.setUserProfile(scope, text)
        repo.deleteMemory(munich.id)
        assertEquals(listOf("User is moving to Munich"), repo.deletedFacts(scope))

        // The memory page's Undo: the row comes back, its bin row stays.
        repo.restoreDeleted(scope, munich)

        assertEquals(text, profile())
        assertEquals("a live memory says it: the nightly build must not take it out", emptyList<String>(), repo.deletedFacts(scope))
    }

    @Test
    fun `Undo after the profile was written again leaves the new text`() = runBlocking {
        add("User lives in Baku")
        val munich = add("User is moving to Munich")
        repo.setUserProfile(scope, "Lives in Baku. Is moving to Munich.")
        repo.deleteMemory(munich.id)
        repo.setUserProfile(scope, "Lives in Baku by the sea.", reason = "synthesis")

        repo.restoreDeleted(scope, munich)

        assertEquals("Lives in Baku by the sea.", profile())
    }

    @Test
    fun `Undo brings back a profile the delete had emptied`() = runBlocking {
        val munich = add("User is moving to Munich")
        repo.setUserProfile(scope, "Moving to Munich.")
        repo.deleteMemory(munich.id)
        assertNull(profile())

        repo.restoreDeleted(scope, munich)

        assertEquals("Moving to Munich.", profile())
        assertTrue("and out of the bin", db.memoryDao().trashFor(listOf(MemoryRepository.profileScopeOf(scope))).isEmpty())
    }

    @Test
    fun `Undo does not bring back a profile he cleared himself`() = runBlocking {
        val munich = add("User is moving to Munich")
        repo.setUserProfile(scope, "Moving to Munich.")
        repo.setUserProfile(scope, "")
        Thread.sleep(5)
        repo.deleteMemory(munich.id)

        repo.restoreDeleted(scope, munich)

        assertNull(profile())
    }

    // ---- the nightly summaries ----

    /** Four memories about Kamran and the summary the nightly pass wrote from them. */
    private suspend fun kamran(): Pair<List<AssistantMemory>, AssistantMemory> {
        val rows = listOf(
            "Kamran fixed the car brakes",
            "Kamran lives in Sumgait",
            "Kamran's birthday is in May",
            "Kamran is moving to Munich",
        ).map { text -> add(text).also { repo.attachEntities(it.id, scope, listOf("Kamran")) } }
        val summary = repo.saveInsight(scope, "Kamran", null, MemoryInsights.content("Kamran", "A friend from Sumgait who is moving to Munich."))
        return rows to summary
    }

    @Test
    fun `a summary built from it goes without a trace and is written again without it`() = runBlocking {
        val (rows, summary) = kamran()
        repo.saveInsight(scope, "Kamran", summary.id, MemoryInsights.content("Kamran", "A friend who fixes cars and is moving to Munich."))

        repo.deleteMemory(rows.last().id)

        assertTrue(repo.getMemoriesOfAssistant(scope).none { isInsightMemory(it.tags) })
        assertEquals("only what he deleted is in the bin", listOf("Kamran is moving to Munich"), repo.recentlyDeleted(scope).map { it.content })
        assertTrue("its older versions held the text too", repo.revisionsFor(summary.id).isEmpty())
        val job = MemoryInsights.jobs(repo.insightGroups(scope)).single()
        assertNull(job.insightId)
        assertEquals(rows.dropLast(1).map { it.content }.toSet(), job.sources.map { it.content }.toSet())
    }

    @Test
    fun `a summary he deleted himself still never comes back`() = runBlocking {
        val (rows, summary) = kamran()
        repo.setUserProfile(scope, "Has a friend, Kamran, in Sumgait.")

        repo.deleteMemory(summary.id)
        assertEquals("a summary has no copy in the profile", "Has a friend, Kamran, in Sumgait.", profile())
        assertEquals("and is not a fact to keep out", emptyList<String>(), repo.deletedFacts(scope))
        repo.deleteMemory(rows.last().id)

        assertTrue(repo.insightGroups(scope).single().dismissed)
        assertTrue(MemoryInsights.jobs(repo.insightGroups(scope)).isEmpty())
    }

    @Test
    fun `a summary written while he deletes one of its memories is not kept`() = runBlocking {
        val (rows, summary) = kamran()
        val rewrite = MemoryInsights.Job("Kamran", rows, insightId = summary.id)
        val fresh = MemoryInsights.Job("Kamran", rows, insightId = null)
        assertTrue(repo.insightJobStands(rewrite) && repo.insightJobStands(fresh))

        repo.deleteMemory(rows.last().id)

        assertFalse("the summary it would rewrite is erased too", repo.insightJobStands(rewrite))
        assertFalse("a new one would keep what the memory said", repo.insightJobStands(fresh))
        assertTrue(repo.insightJobStands(fresh.copy(sources = rows.dropLast(1))))
    }

    // ---- compaction ----

    private suspend fun distill(vararg ops: MemoryOp, offered: Set<Int> = emptySet()) = applyMemoryOps(
        ops = ops.toList(),
        offeredIds = offered,
        memoryAssistantId = scope,
        sourceConversationId = "c1",
        repo = repo,
        journal = null,
        provenanceBase = Provenance(BeliefSource.SAID, conversationId = "c1", viaCompaction = true),
    )

    private suspend fun texts() = repo.getMemoriesOfAssistant(scope).map { it.content }.toSet()

    @Test
    fun `a compaction summary does not save the same deleted memory again`() = runBlocking {
        val tea = add("User likes green tea")
        val munich = add("User is moving to Munich")
        repo.deleteMemory(munich.id)

        val applied = distill(
            MemoryOp.Add("User is  moving to munich"),
            MemoryOp.Add("User is moving to: Munich!"),
            MemoryOp.Update(tea.id, "User is moving to Munich", reason = "conflict"),
            offered = setOf(tea.id),
        )

        assertTrue(applied.isEmpty)
        assertEquals(setOf("User likes green tea"), texts())
    }

    @Test
    fun `a change to what he deleted is a new fact and is saved`() = runBlocking {
        // It names the old fact, and half of its words are the same.
        listOf("User pays for the GitHub Pro plan", "User works at Acme", "User keeps backups on a Norvik server", "User likes coffee")
            .forEach { repo.deleteMemory(add(it).id) }
        val changes = listOf(
            "User cancelled the GitHub Pro plan",
            "User left Acme and now works at Globex",
            "User moved his backups from Norvik to a home disk",
        )

        distill(*changes.map { MemoryOp.Add(it) }.toTypedArray())
        distill(MemoryOp.Add("User quit coffee on his doctor's advice"))

        assertEquals(changes.toSet() + "User quit coffee on his doctor's advice", texts())
    }

    @Test
    fun `a change that repeats every word of what he deleted is saved`() = runBlocking {
        val long = "User is moving to Munich with his family in early spring"
        listOf("User is learning German", "User is dating Leyla", long).forEach { repo.deleteMemory(add(it).id) }
        val changes = listOf(
            "User gave up learning German",
            "User broke up with Leyla after dating for a year",
            // Six of its seven words are the old ones.
            "User postponed moving to Munich with his family in early spring",
        )
        changes.forEach { distill(MemoryOp.Add(it)) }
        assertEquals(changes.toSet(), texts())

        // The other side: the facts themselves are not, though the changes repeat them.
        assertEquals(setOf("User is learning German", "User is dating Leyla", long), repo.factsNotToSaveAgain(scope).toSet())
        distill(MemoryOp.Add("User is learning German."), MemoryOp.Add(long.uppercase()))
        assertEquals(changes.toSet(), texts())
    }

    @Test
    fun `a small word can be the change`() = runBlocking {
        repo.deleteMemory(add("User is moving to Munich").id)
        distill(MemoryOp.Add("User is moving from Munich"))
        assertEquals(setOf("User is moving from Munich"), texts())
    }

    @Test
    fun `another number or date in the same words is a new fact`() = runBlocking {
        listOf("User works with GPT 5", "User pays 12.50 for lunch", "User flies to Baku on 03.05.2027")
            .forEach { repo.deleteMemory(add(it).id) }
        val changes = listOf("User works with GPT 5.5", "User pays 50.12 for lunch", "User flies to Baku on 05.03.2027")
        distill(*changes.map { MemoryOp.Add(it) }.toTypedArray())
        assertEquals(changes.toSet(), texts())

        distill(MemoryOp.Add("User works with GPT 5."), MemoryOp.Add("On 03.05.2027 user flies to Baku"))
        assertEquals("the same number and day are not", changes.toSet(), texts())
    }

    @Test
    fun `other facts in that summary are saved`() = runBlocking {
        val munich = add("User is moving to Munich")
        val dentist = add("Dentist appointment March 3")
        val meat = add("User does not eat meat")
        listOf(munich, dentist, meat).forEach { repo.deleteMemory(it.id) }

        distill(
            MemoryOp.Add("User's brother studied in Munich"),
            MemoryOp.Add("Dentist appointment March 5"),
            MemoryOp.Add("User eats meat on Sundays"),
            MemoryOp.Add("User bought a red bicycle"),
        )

        assertEquals(
            setOf("User's brother studied in Munich", "Dentist appointment March 5", "User eats meat on Sundays", "User bought a red bicycle"),
            texts(),
        )
    }

    @Test
    fun `saying it again in a new message saves it`() = runBlocking {
        val munich = add("User is moving to Munich")
        repo.deleteMemory(munich.id)

        applyMemoryOps(
            ops = listOf(MemoryOp.Add("User is moving to Munich")),
            offeredIds = emptySet(),
            memoryAssistantId = scope,
            sourceConversationId = "c2",
            repo = repo,
            journal = null,
            provenanceBase = Provenance(BeliefSource.SAID, conversationId = "c2"),
        )

        assertEquals(setOf("User is moving to Munich"), texts())
        assertEquals("he said it again: nothing to take out tonight", emptyList<String>(), repo.deletedFacts(scope))
    }

    // ---- what the nightly build is told ----

    @Test
    fun `a memory that is left and says more still says it, one with another day does not`() = runBlocking {
        add("User is moving to Munich in autumn")
        add("Dentist appointment March 5")
        // He tidied up the shorter copy: the profile must keep the move.
        repo.deleteMemory(add("User is moving to Munich").id)
        assertEquals(emptyList<String>(), repo.deletedFacts(scope))

        repo.deleteMemory(add("Dentist appointment March 3").id)
        assertEquals(listOf("Dentist appointment March 3"), repo.deletedFacts(scope))
    }

    @Test
    fun `only his own deletes since the last build are named`() = runBlocking {
        val old = add("User collects stamps")
        val first = add("User is moving to Munich")
        val second = add("User is moving to Munich in autumn")
        val violin = add("User plays the violin")
        repo.setUserProfile(scope, "Plays the violin.")
        repo.deleteMemory(old.id)
        Thread.sleep(5)
        repo.setUserProfile(scope, "Plays the violin well.", reason = "synthesis")
        val builtAt = repo.profileBuiltAt(repo.getUserProfile(scope)!!)!!
        Thread.sleep(5)
        repo.mergeDuplicate(removeId = first.id, keepId = second.id, scopeId = scope)
        repo.deleteMemory(violin.id)

        assertEquals(listOf("User plays the violin"), repo.deletedFacts(scope, sinceMs = builtAt))
        assertTrue(repo.recentlyDeleted(scope).any { it.reason == MemoryTrashReason.MERGED.wire })
    }

    @Test
    fun `his own profile is told apart from the nightly build's`() = runBlocking {
        suspend fun byBuild() = repo.profileWrittenByBuild(repo.getUserProfile(scope)!!)
        repo.setUserProfile(scope, "Plays the violin.")
        assertFalse("he wrote it", byBuild())
        repo.setUserProfile(scope, "Plays the violin every day.")
        assertFalse("and edited it", byBuild())
        Thread.sleep(5)
        repo.setUserProfile(scope, "Plays the violin well.", reason = "synthesis")
        assertTrue(byBuild())
        Thread.sleep(5)
        repo.setUserProfile(scope, "Plays the violin and the piano.")
        assertFalse("he edited it since", byBuild())
    }
}
