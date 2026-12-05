package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.room.Room
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * audit-2026-10-23 2.3 - merge-import (BackupBrowser.importConversations) copied the conversation,
 * its nodes, artifacts, attachments, favorites and compaction, and stopped there. Two
 * conversation-OWNED tables were left behind, which is what the chat cards render:
 * ResearchRunEntity (question + full reportMd + sources) and VideoGenTaskEntity (prompt +
 * status + output path). A merged chat therefore showed a research card that opened nothing and
 * a video task that no longer existed.
 *
 * The scoping queries are exercised against a real in-memory Room; the copy wiring is pinned as
 * source because driving the merge needs a real archive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MergeImportSideTablesTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun run(id: String, conversationId: String?) = ResearchRunEntity(
        id = id,
        question = "q-$id",
        status = "done",
        reportMd = "report-$id",
        conversationId = conversationId,
        createdAt = 1L,
        updatedAt = 1L,
    )

    private fun task(id: String, conversationId: String?) = VideoGenTaskEntity(
        id = id,
        provider = "grok",
        taskId = "t-$id",
        modelId = "m",
        prompt = "p-$id",
        paramsJson = "{}",
        status = "done",
        conversationId = conversationId,
        createdAt = 1L,
        updatedAt = 1L,
    )

    @Test
    fun `research runs are scoped to their conversation`() = runBlocking<Unit> {
        val dao = db.researchRunDao()
        dao.insert(run("a1", "conv-a"))
        dao.insert(run("a2", "conv-a"))
        dao.insert(run("b1", "conv-b"))
        dao.insert(run("orphan", null))

        val forA = dao.forConversation("conv-a")
        assertEquals(2, forA.size)
        assertTrue(forA.all { it.conversationId == "conv-a" })
    }

    @Test
    fun `video tasks are scoped to their conversation`() = runBlocking<Unit> {
        val dao = db.videoGenTaskDao()
        dao.insert(task("v1", "conv-a"))
        dao.insert(task("v2", "conv-b"))

        val forA = dao.forConversation("conv-a")
        assertEquals(1, forA.size)
        assertEquals("v1", forA.single().id)
    }

    @Test
    fun `insertAll is idempotent for a re-import`() = runBlocking<Unit> {
        val dao = db.researchRunDao()
        val rows = listOf(run("a1", "conv-a"), run("a2", "conv-a"))
        dao.insertAll(rows)
        dao.insertAll(rows) // a second merge of the same conversation must not duplicate
        assertEquals(2, dao.forConversation("conv-a").size)
    }

    @Test
    fun `merge-import copies the two conversation-owned side tables`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val src = File(dir, "app/src/main/java/me/rerere/rikkahub/data/sync/BackupBrowser.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "a merged conversation must bring its research reports",
            src.contains("copyResearchRuns(staged, conversationId)"),
        )
        assertTrue(
            "a merged conversation must bring its video tasks",
            src.contains("copyVideoTasks(staged, archive, conversationId)"),
        )
        assertTrue("a merged room must bring its task board", src.contains("database.roomTaskDao().upsert"))
        assertTrue("a merged room must bring its claims", src.contains("database.roomClaimDao().insert"))
        assertTrue("spilled tool outputs come along", src.contains("FileFolders.TOOL_OUTPUTS"))
        assertTrue("the merge reads the stashed versions", src.contains("getStashedNodesOfConversationPaged(id, Int.MAX_VALUE, 0)"))
        assertTrue("a merged node stays branched", src.contains("branched = entity.branched"))
        assertTrue(
            "an unreadable stashed page does not fail the chat",
            src.contains("runCatching { staged.messageNodeDao().getStashedNodesOfConversationPaged(id, Int.MAX_VALUE, 0) }"),
        )
    }

    @Test
    fun `a stashed version that does not decode is left out, not the chat`() {
        val question = Uuid.random()
        val shown = listOf(row(question, 0, listOf(message(MessageRole.USER, "Plan the trip"))))
        val broken = MessageNodeEntity(
            id = Uuid.random().toString(), conversationId = "conv-a", nodeIndex = 0,
            messages = "{not json", selectIndex = 0, branchOwner = Uuid.random().toString(),
        )

        val nodes = nodesFromRows(shown, listOf(broken), ::decode)

        assertEquals(listOf(question), nodes.map { it.id })
    }

    private fun message(role: MessageRole, text: String, id: Uuid = Uuid.random()) =
        UIMessage(id = id, role = role, parts = listOf(UIMessagePart.Text(text)))

    private fun row(id: Uuid, index: Int, messages: List<UIMessage>, select: Int = 0, owner: Uuid? = null, branched: Boolean = false) =
        MessageNodeEntity(
            id = id.toString(), conversationId = "conv-a", nodeIndex = index,
            messages = JsonInstant.encodeToString(messages), selectIndex = select,
            branchOwner = owner?.toString(), branched = branched,
        )

    private fun decode(entity: MessageNodeEntity) = MessageNode(
        id = Uuid.parse(entity.id),
        messages = JsonInstant.decodeFromString<List<UIMessage>>(entity.messages),
        selectIndex = entity.selectIndex,
        branched = entity.branched,
    )

    @Test
    fun `a merged chat keeps its other versions`() {
        val firstAnswer = Uuid.random()
        val question = Uuid.random()
        val answers = Uuid.random()
        val shownFollowUp = Uuid.random()
        val stashedFollowUp = Uuid.random()
        val shown = listOf(
            row(question, 0, listOf(message(MessageRole.USER, "Plan the trip"))),
            row(
                answers, 1,
                listOf(message(MessageRole.ASSISTANT, "Version one", firstAnswer), message(MessageRole.ASSISTANT, "Version two")),
                select = 1, branched = true,
            ),
            row(shownFollowUp, 2, listOf(message(MessageRole.USER, "Book version two"))),
        )
        // What the first version led to, stashed while version two is shown.
        val stashed = listOf(row(stashedFollowUp, 0, listOf(message(MessageRole.USER, "Book version one")), owner = firstAnswer))

        val nodes = nodesFromRows(shown, stashed, ::decode)

        assertEquals(listOf(question, answers, shownFollowUp), nodes.map { it.id })
        assertTrue("still branched", nodes[1].branched)
        assertEquals(listOf(stashedFollowUp), nodes[1].branches[firstAnswer]?.map { it.id })
        assertEquals(nodes.size, nodesFromRows(shown, emptyList(), ::decode).size)
    }
}
