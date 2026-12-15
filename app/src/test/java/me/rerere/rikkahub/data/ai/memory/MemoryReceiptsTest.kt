package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** M7a - a reply says what it noted, and Undo takes back exactly that. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryReceiptsTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = "a1"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
        MemoryReceipts.clear()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun apply(ops: List<MemoryOp>, offered: Set<Int> = emptySet()) =
        applyMemoryOps(ops, offered, scope, sourceConversationId = "c1", repo = repo, journal = null)

    @Test
    fun `a new memory is noted, and undo deletes it`() = runBlocking {
        val since = System.currentTimeMillis()
        val applied = apply(listOf(MemoryOp.Add("User moved to Munich")))
        val noted = notedFrom(repo, applied, since)
        assertEquals(listOf("User moved to Munich"), noted.map { it.content })
        assertTrue(undoNoted(repo, noted.single()))
        assertTrue(repo.getMemoriesOfAssistant(scope).isEmpty())
    }

    @Test
    fun `a rewrite is noted as updated, and undo brings the old text back`() = runBlocking {
        val id = apply(listOf(MemoryOp.Add("User lives in Baku"))).added.single()
        Thread.sleep(5)
        val since = System.currentTimeMillis()
        val applied = apply(listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")), offered = setOf(id))
        val noted = notedFrom(repo, applied, since).single()
        assertTrue(noted.updated)
        assertTrue(undoNoted(repo, noted))
        assertEquals("User lives in Baku", repo.getMemoriesOfAssistant(scope).single().content)
    }

    @Test
    fun `undo restores this batch's revision even after a later change`() = runBlocking {
        val id = apply(listOf(MemoryOp.Add("User lives in Baku"))).added.single()
        Thread.sleep(5)
        val since = System.currentTimeMillis()
        val applied = apply(listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")), offered = setOf(id))
        val noted = notedFrom(repo, applied, since).single()
        Thread.sleep(5)
        // A later turn (or the night) changed the row again before he tapped Undo.
        repo.updateContent(id, "User lives in Berlin, in Mitte", reason = "update")

        assertTrue(undoNoted(repo, noted))

        assertEquals("User lives in Baku", repo.getMemoriesOfAssistant(scope).single().content)
    }

    @Test
    fun `undo restores this batch's own revision when another writer changed the row meanwhile`() = runBlocking {
        val id = apply(listOf(MemoryOp.Add("User lives in Baku"))).added.single()
        Thread.sleep(5)
        val since = System.currentTimeMillis()
        // Another writer (a second chat on the shared pool, or the previous turn's extraction)
        // rewrote the row after this batch started and before it applied.
        repo.updateContent(id, "User lives in Paris", reason = "update")
        val applied = apply(listOf(MemoryOp.Update(id, "User lives in Berlin", reason = "conflict")), offered = setOf(id))
        val noted = notedFrom(repo, applied, since).single()

        assertTrue(undoNoted(repo, noted))

        // Undo takes back this batch's rewrite only, not the other writer's.
        assertEquals("User lives in Paris", repo.getMemoriesOfAssistant(scope).single().content)
    }

    @Test
    fun `an add that merged into an older unchanged row notes nothing, so undo can never delete it`() = runBlocking {
        apply(listOf(MemoryOp.Add("User's sister Nigar lives in Ganja")))
        Thread.sleep(5)
        val since = System.currentTimeMillis()
        val applied = apply(listOf(MemoryOp.Add("User's sister Nigar lives in Ganja")))
        assertTrue(applied.added.isNotEmpty())
        assertTrue(notedFrom(repo, applied, since).isEmpty())
    }

    @Test
    fun `the default merged extraction notes what it saved, like the memory-only path`() = runBlocking {
        // With commitments on (the default) the merged path ran, and it never posted a receipt.
        val noted = applyAndNote(
            ops = listOf(MemoryOp.Add("User's sister Şəbnəm is a doctor")),
            offers = emptyList(),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            replyId = "reply-1",
            repo = repo,
            journal = null,
        )
        assertEquals(listOf("User's sister Şəbnəm is a doctor"), noted.map { it.content })
        assertEquals(noted, MemoryReceipts.current("reply-1"))

        val aux = me.rerere.rikkahub.testsupport.SourcePin.stripComments(
            me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt"),
        )
        for (path in listOf("fun extractMemoriesAfterTurn(", "fun extractMerged(")) {
            val body = aux.substringAfter(path)
                .substringBefore("\n    internal suspend fun ")
                .substringBefore("\n    private suspend fun ")
            assertTrue("$path must post the receipt", body.contains("applyAndNote("))
            assertTrue("$path must offer entity-linked memories too", body.contains("extractionOffers("))
        }
    }

    @Test
    fun `an edit from the receipt is recorded as his own words`() = runBlocking {
        val since = System.currentTimeMillis()
        val applied = apply(listOf(MemoryOp.Add("User moved to Munich")))
        val noted = notedFrom(repo, applied, since).single()
        assertEquals(me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.SAID, repo.beliefs!!.view(noted.id)!!.source)

        editNoted(repo, noted, "  User moved to Munich in October ")

        assertEquals("User moved to Munich in October", repo.getMemoriesOfAssistant(scope).single().content)
        assertEquals(me.rerere.rikkahub.data.ai.memory.belief.BeliefSource.OWNER, repo.beliefs!!.view(noted.id)!!.source)
        assertTrue(
            repo.beliefs!!.evidence(noted.id).any {
                it.channel == me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel.CONTRADICTION &&
                    it.note == "You corrected: User moved to Munich"
            },
        )
    }

    @Test
    fun `receipts are kept per reply and dismissed`() {
        MemoryReceipts.post("m1", listOf(NotedMemory(1, "x", updated = false)))
        MemoryReceipts.post("m2", emptyList())
        assertEquals(1, MemoryReceipts.current("m1")?.size)
        assertNull(MemoryReceipts.current("m2"))
        MemoryReceipts.dismiss("m1")
        assertNull(MemoryReceipts.current("m1"))
    }
}
