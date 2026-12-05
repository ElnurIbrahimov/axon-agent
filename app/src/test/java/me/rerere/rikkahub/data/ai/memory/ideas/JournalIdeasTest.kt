package me.rerere.rikkahub.data.ai.memory.ideas

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.IDEA_KIND
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.buildEpisodePrompt
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.parseEpisode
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

/** Memory plan 3.4 - the nightly page finds his ideas in the same call; it never doubles one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JournalIdeasTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val looped = "User proposes a recurrent reasoning core that loops over its layers"
    private val labels = "User proposes labelling medical images with weak supervision"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `the page prompt asks for his own ideas in the same call`() {
        val prompt = buildEpisodePrompt("2026-11-22", "## chat", emptyList())
        assertTrue(prompt, prompt.contains("\"ideas\": [{\"statement\""))
        assertTrue(prompt, prompt.contains("never the assistant's unless they adopted it"))
        assertTrue(prompt, prompt.contains("\"open_loops\""))
    }

    @Test
    fun `page ideas parse bounded and clean, and the page itself still parses`() {
        val answer = """```json
            {"summary":"You sketched two research directions and parked one.","decisions":[],"open_loops":[],"recurring":[],
             "ideas":[{"statement":"$looped","status":"parked"},{"statement":"short","status":"active"},
                      "$labels",{"statement":"What if we tried looping?"},{"statement":"$looped","status":"active"},
                      {"statement":"User proposes a third idea about routing","status":"realized"}]}```"""
        assertEquals(
            listOf(
                PageIdea(looped, IdeaStatus.PARKED),
                PageIdea(labels, IdeaStatus.ACTIVE),
                PageIdea("User proposes a third idea about routing", IdeaStatus.ACTIVE),
            ),
            parsePageIdeas(answer),
        )
        assertEquals("You sketched two research directions and parked one.", parseEpisode(answer, "2026-11-22", emptyList())?.summary)
        assertTrue(parsePageIdeas("""{"summary":"A quiet day with nothing new."}""").isEmpty())
        assertTrue(parsePageIdeas("no json at all").isEmpty())
    }

    @Test
    fun `page ideas are recorded from the journal once, and never double an idea his chat noted`() = runBlocking {
        val ideas = repo.ideas!!
        val chatIdea = applyMemoryOps(
            listOf(MemoryOp.Add(looped, kind = IDEA_KIND)),
            emptySet(),
            MemoryRepository.GLOBAL_MEMORY_ID,
            sourceConversationId = "c1",
            repo = repo,
            journal = null,
        ).added.single()
        val page = listOf(
            PageIdea("User proposes a recurrent reasoning core that loops over its own layers", IdeaStatus.ACTIVE),
            PageIdea(labels, IdeaStatus.PARKED),
        )

        assertEquals(1, ideas.recordFromPage(page, "2026-11-22"))
        val fromPage = ideas.ideas().single { it.originType == IdeaOrigins.JOURNAL }
        assertEquals(labels, fromPage.text)
        assertEquals(IdeaStatus.PARKED, fromPage.status)
        assertEquals("2026-11-22", fromPage.originRef)
        assertNull(fromPage.parentMemoryId)
        val row = repo.getByIds(listOf(fromPage.memoryId)).single()
        assertEquals(IDEA_KIND, memoryKindOf(row.tags))
        assertTrue(repo.getGlobalMemories().any { it.id == fromPage.memoryId })

        // The same page again (a manual re-run) adds nothing.
        assertEquals(0, ideas.recordFromPage(page, "2026-11-22"))
        assertEquals(setOf(chatIdea, fromPage.memoryId), ideas.ideas().map { it.memoryId }.toSet())
    }

    @Test
    fun `an idea he re-invents from a page was proposed on the page's day`() = runBlocking {
        val ideas = repo.ideas!!
        assertEquals(1, ideas.recordFromPage(listOf(PageIdea(labels, IdeaStatus.PARKED)), "2026-11-22"))
        val again = applyMemoryOps(
            listOf(MemoryOp.Add("User proposes labelling medical images with weak supervision again", kind = IDEA_KIND)),
            emptySet(),
            MemoryRepository.GLOBAL_MEMORY_ID,
            sourceConversationId = "c9",
            repo = repo,
            journal = null,
        ).added.single()
        val note = ideas.reinventionNote(again)!!
        assertNull("a page is not a chat", note.chatTitle)
        val pageDay = java.time.Instant.ofEpochMilli(note.proposedAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
        assertEquals(LocalDate.of(2026, 11, 22), pageDay)
        assertNull("parked without a reason says nothing about why", note.parkedBecause)
    }
}
