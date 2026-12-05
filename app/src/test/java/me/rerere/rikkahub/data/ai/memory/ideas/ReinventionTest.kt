package me.rerere.rikkahub.data.ai.memory.ideas

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.EmbeddingGateway
import me.rerere.rikkahub.data.ai.memory.IDEA_KIND
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.MemoryReceipts
import me.rerere.rikkahub.data.ai.memory.applyAndNote
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.encodeFloats
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.ui.components.message.reinventionReceipt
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

/** Memory plan 3.4 - an idea he had before is caught: linked to the older one, never merged into it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReinventionTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = MemoryRepository.GLOBAL_MEMORY_ID
    private val zone = ZoneId.of("Asia/Baku")
    private val looped = "User proposes a recurrent reasoning core that loops over its layers"
    private val loopedAgain = "User proposes a recurrent reasoning core that loops over its own layers"

    /** Vectors by text; a text without one cannot be embedded. */
    private val vectors = mutableMapOf<String, FloatArray>()
    private val gateway = object : EmbeddingGateway {
        override fun enqueue(memoryId: Int, content: String) = Unit
        override suspend fun embedText(text: String): FloatArray? = vectors[text]
        override suspend fun backfill(batchSize: Int): Int = 0
        override suspend fun currentModelId(): String = "test-embed"
    }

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

    private suspend fun chat(id: String, title: String) {
        db.conversationDao().insert(
            ConversationEntity(
                id = id,
                assistantId = "assistant",
                title = title,
                nodes = "[]",
                createAt = 1L,
                updateAt = 1L,
                chatSuggestions = "[]",
                isPinned = false,
            ),
        )
    }

    private suspend fun idea(content: String, conversationId: String, meta: IdeaMeta? = null, repository: MemoryRepository = repo): Int =
        applyMemoryOps(
            listOf(MemoryOp.Add(content, kind = IDEA_KIND, idea = meta)),
            emptySet(),
            scope,
            sourceConversationId = conversationId,
            repo = repository,
            journal = null,
        ).added.single()

    @Test
    fun `an idea he had before is linked to it, never merged into it`() = runBlocking {
        // The same two sentences as plain facts merge into one row (the paraphrase merge).
        applyMemoryOps(listOf(MemoryOp.Add(looped)), emptySet(), "facts", "c0", repo, null)
        applyMemoryOps(listOf(MemoryOp.Add(loopedAgain)), emptySet(), "facts", "c0", repo, null)
        assertEquals(1, repo.getMemoriesOfAssistant("facts").size)

        val first = idea(looped, "c1")
        val second = idea(loopedAgain, "c2")

        assertNotEquals(first, second)
        assertEquals(listOf(looped, loopedAgain).sorted(), repo.getMemoriesOfAssistant(scope).map { it.content }.sorted())
        val row = db.beliefDao().getIdea(second)!!
        assertEquals(first, row.parentMemoryId)
        assertTrue(row.metaJson.orEmpty(), row.metaJson.orEmpty().contains("\"reinvented_of\":$first"))
        assertEquals(first, repo.ideas!!.reinventionOf(second)?.memoryId)
        assertNull(repo.ideas!!.reinventionOf(first))
    }

    @Test
    fun `ideas with a different number or a negation are not linked, nor unrelated ones`() = runBlocking {
        val seven = idea("User proposes training the reasoning core on 7B models", "c1")
        val seventy = idea("User proposes training the reasoning core on 70B models", "c2")
        val not = idea("User proposes not training the reasoning core on 7B models", "c3")
        val other = idea("User proposes a cheaper way to label medical images", "c4")
        assertNull(db.beliefDao().getIdea(seventy)!!.parentMemoryId)
        assertNull(db.beliefDao().getIdea(not)!!.parentMemoryId)
        assertNull(db.beliefDao().getIdea(other)!!.parentMemoryId)
        assertNull(db.beliefDao().getIdea(seven)!!.parentMemoryId)
    }

    @Test
    fun `with vectors the cosine decides`() = runBlocking {
        val embedded = MemoryRepository(db.memoryDao(), embeddingService = gateway, database = db)
        val first = idea("User proposes a recurrent reasoning core", "c1", repository = embedded)
        db.memoryDao().updateEmbedding(first, encodeFloats(floatArrayOf(1f, 0f)), "test-embed")

        // Different words, same meaning: linked.
        val reworded = "User wants a model that thinks in loops over its layers"
        vectors[reworded] = floatArrayOf(0.95f, 0.05f)
        assertEquals(first, db.beliefDao().getIdea(idea(reworded, "c2", repository = embedded))!!.parentMemoryId)

        // Same words, a different meaning by the vectors: not linked.
        val robots = "User proposes a recurrent reasoning core for robots"
        vectors[robots] = floatArrayOf(0f, 1f)
        assertNull(db.beliefDao().getIdea(idea(robots, "c3", repository = embedded))!!.parentMemoryId)
    }

    @Test
    fun `the receipt says when and where he had it, and why it was parked`() = runBlocking {
        chat("c1", "Lighthouse")
        val first = idea(looped, "c1", IdeaMeta(IdeaStatus.PARKED, "no GPU budget", "cheap 7B training"))
        Thread.sleep(5)

        val noted = applyAndNote(
            ops = listOf(MemoryOp.Add(loopedAgain, kind = IDEA_KIND)),
            offers = emptyList(),
            memoryAssistantId = scope,
            sourceConversationId = "c2",
            replyId = "reply-1",
            repo = repo,
            journal = null,
        )
        val note = noted.single().reinvention!!
        assertEquals("Lighthouse", note.chatTitle)
        assertEquals("no GPU budget", note.parkedBecause)
        assertEquals(db.beliefDao().getIdea(first)!!.createdAt, note.proposedAtMs)
        assertEquals(noted, MemoryReceipts.current("reply-1"))

        val context = RuntimeEnvironment.getApplication()
        val third = LocalDate.of(2026, 10, 3).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val full = ReinventionNote(proposedAtMs = third, chatTitle = "Lighthouse", parkedBecause = "no GPU budget.")
        val (res, args) = reinventionReceipt(full, Locale.ENGLISH, zone)
        assertEquals("You proposed this on 3 Oct in \"Lighthouse\"; parked because no GPU budget.", context.getString(res, *args))
        val (bareRes, bareArgs) = reinventionReceipt(full.copy(chatTitle = null, parkedBecause = null), Locale.ENGLISH, zone)
        assertEquals("You proposed this on 3 Oct.", context.getString(bareRes, *bareArgs))
    }

    @Test
    fun `a new idea that re-invents nothing gets a plain receipt`() = runBlocking {
        val noted = applyAndNote(
            ops = listOf(MemoryOp.Add(looped, kind = IDEA_KIND)),
            offers = emptyList(),
            memoryAssistantId = scope,
            sourceConversationId = "c1",
            replyId = "reply-2",
            repo = repo,
            journal = null,
        )
        assertNull(noted.single().reinvention)
    }
}
