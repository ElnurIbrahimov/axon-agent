package me.rerere.rikkahub.data.ai.memory.ideas

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.ARCHIVE_EXEMPT_KINDS
import me.rerere.rikkahub.data.ai.memory.IDEA_KIND
import me.rerere.rikkahub.data.ai.memory.MEMORY_KINDS
import me.rerere.rikkahub.data.ai.memory.MemoryOp
import me.rerere.rikkahub.data.ai.memory.appendMemoryExtractionRules
import me.rerere.rikkahub.data.ai.memory.applyMemoryOps
import me.rerere.rikkahub.data.ai.memory.memoryKindOf
import me.rerere.rikkahub.data.ai.memory.parseExtractionOps
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.service.chat.profileExcludes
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

/** Memory plan 3.4 - his ideas come out of extraction with their life, and land as idea rows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IdeaExtractionTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private val scope = MemoryRepository.GLOBAL_MEMORY_ID
    private val looped = "User proposes a recurrent reasoning core that loops over its layers"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun chat(id: String, title: String, roomMode: String = "") {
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
                roomMode = roomMode,
            ),
        )
    }

    private suspend fun apply(op: MemoryOp, conversationId: String = "c1", offered: Set<Int> = emptySet()) =
        applyMemoryOps(listOf(op), offered, scope, sourceConversationId = conversationId, repo = repo, journal = null)

    @Test
    fun `an idea parses with its status, why and what would revive it`() {
        val ops = parseExtractionOps(
            """{"ops":[{"op":"add","content":"$looped","kind":"idea",
               "idea":{"status":"parked","why":"no GPU budget for training","revive_if":"cheap training of looped models at 7B"}}]}""",
        )
        val add = ops.single() as MemoryOp.Add
        assertEquals(IDEA_KIND, add.kind)
        assertEquals(IdeaMeta(IdeaStatus.PARKED, "no GPU budget for training", "cheap training of looped models at 7B"), add.idea)
    }

    @Test
    fun `the idea object alone makes an idea, another kind drops it, and an unknown status is left out`() {
        val ops = parseExtractionOps(
            """{"ops":[
               {"op":"add","content":"User proposes routing tokens by their difficulty","idea":{"status":"active"}},
               {"op":"add","content":"User is building the Orchard repository","kind":"project","idea":{"status":"parked"}},
               {"op":"update","id":4,"content":"User parked the token routing idea for now","kind":"idea","idea":{"status":"someday","why":"waiting for data"}}]}""",
        )
        val (idea, project, update) = ops
        assertEquals(IDEA_KIND, (idea as MemoryOp.Add).kind)
        assertEquals(IdeaStatus.ACTIVE, idea.idea?.status)
        assertEquals("project", (project as MemoryOp.Add).kind)
        assertNull(project.idea)
        assertEquals(IDEA_KIND, (update as MemoryOp.Update).kind)
        assertEquals(IdeaMeta(status = null, why = "waiting for data", reviveIf = null), update.idea)
    }

    @Test
    fun `ideas are a kind the extractor is taught, never archived and never in the profile`() {
        assertTrue(IDEA_KIND in MEMORY_KINDS)
        assertTrue(IDEA_KIND in ARCHIVE_EXEMPT_KINDS)
        val rules = buildString { appendMemoryExtractionRules(LocalDate.of(2026, 11, 23)) }
        assertTrue(rules, rules.contains("\"kind\":\"idea\""))
        assertTrue(rules, rules.contains("\"revive_if\""))
        assertTrue(rules, rules.contains("never the assistant's unless he"))
        assertTrue(profileExcludes("kind:idea"))
    }

    @Test
    fun `the applier records an idea heard in a chat, with its life`() = runBlocking {
        chat("c1", "Lighthouse")
        val id = apply(MemoryOp.Add(looped, kind = IDEA_KIND, idea = IdeaMeta(IdeaStatus.PARKED, "no GPU budget", "cheap 7B training"))).added.single()

        val row = db.beliefDao().getIdea(id)!!
        assertEquals(IdeaStatus.PARKED, row.status)
        assertEquals("no GPU budget", row.statusReason)
        assertEquals("cheap 7B training", row.revivalCondition)
        assertEquals(IdeaOrigins.CHAT, row.originType)
        assertEquals("c1", row.originRef)
        assertNull(row.parentMemoryId)
        assertEquals(IDEA_KIND, memoryKindOf(repo.getByIds(listOf(id)).single().tags))
        assertEquals(listOf(id), repo.ideas!!.ideas(IdeaStatus.PARKED).map { it.memoryId })
    }

    @Test
    fun `an idea heard in a room says so, and a plain fact makes no idea`() = runBlocking {
        chat("r1", "Model panel", roomMode = "panel")
        val idea = apply(MemoryOp.Add(looped, kind = IDEA_KIND), conversationId = "r1").added.single()
        assertEquals(IdeaOrigins.ROOM, db.beliefDao().getIdea(idea)!!.originType)
        assertEquals(IdeaStatus.ACTIVE, db.beliefDao().getIdea(idea)!!.status)

        val fact = apply(MemoryOp.Add("User lives in Baku with his family")).added.single()
        assertNull(db.beliefDao().getIdea(fact))
    }

    @Test
    fun `a re-mention without a status keeps a parked idea parked, an explicit one changes it`() = runBlocking {
        val id = apply(MemoryOp.Add(looped, kind = IDEA_KIND, idea = IdeaMeta(IdeaStatus.PARKED, "no GPU budget", null))).added.single()

        apply(MemoryOp.Update(id, "$looped, trained end to end", kind = IDEA_KIND), offered = setOf(id))
        assertEquals(IdeaStatus.PARKED, db.beliefDao().getIdea(id)!!.status)
        assertEquals("no GPU budget", db.beliefDao().getIdea(id)!!.statusReason)

        apply(MemoryOp.Update(id, "$looped, trained end to end now", kind = IDEA_KIND, idea = IdeaMeta(status = IdeaStatus.ACTIVE)), offered = setOf(id))
        val row = db.beliefDao().getIdea(id)!!
        assertEquals(IdeaStatus.ACTIVE, row.status)
        assertNull("a revived idea no longer carries why it was parked", row.statusReason)
    }
}
