package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity
import me.rerere.rikkahub.data.db.entity.CronApprovalEntity
import me.rerere.rikkahub.data.db.entity.HerProjectEntity
import me.rerere.rikkahub.data.db.entity.MemoryEvidenceEntity
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.db.entity.ScheduledJobRunEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Tables that name a conversation with no foreign key. Research reports, video tasks, artifacts and
 * parked cron approvals were already purged with the chat; the room's work board (task text and
 * results), the Telegram chat binding (the next message landed in a conversation that no longer
 * exists), and links from cron run history and Study projects were left behind. The board and
 * binding now go with the chat; run history and projects keep their rows and lose the link.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ConversationLinkPurgeTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(conversationId: String, n: Long) {
        db.researchRunDao().insert(
            ResearchRunEntity(id = "research-$conversationId", question = "q", status = "done", createdAt = 1, updatedAt = 1, conversationId = conversationId),
        )
        db.videoGenTaskDao().insert(
            VideoGenTaskEntity(
                id = "video-$conversationId", provider = "p", taskId = "t", modelId = "m", prompt = "a cat",
                paramsJson = "{}", status = "done", createdAt = 1, updatedAt = 1, conversationId = conversationId,
            ),
        )
        db.artifactDao().upsert(
            ArtifactEntity(
                id = "artifact-$conversationId", title = "a", kind = "markdown", content = "body", contentHash = "h",
                source = "chat", createdAt = 1, updatedAt = 1, conversationId = conversationId,
            ),
        )
        db.cronApprovalDao().insert(
            CronApprovalEntity(
                id = "approval-$conversationId", jobId = "job", conversationId = conversationId, toolName = "tool",
                argsJson = "{}", createdAtMs = 1, status = "parked",
            ),
        )
        db.roomTaskDao().upsert(
            RoomTaskEntity(
                id = "task-$conversationId", conversationId = conversationId, title = "t", status = "open",
                createdAtMs = 1, updatedAtMs = 1,
            ),
        )
        db.telegramChatDao().upsert(TelegramChatEntity(chatId = n, conversationId = conversationId, createdAtMs = 1, lastMessageAtMs = 1))
        db.scheduledJobRunDao().insert(
            ScheduledJobRunEntity(
                id = "run-$conversationId", jobId = "job", mode = "llm", scheduledAtMs = 1, startedAtMs = 1,
                outcome = "success", conversationId = conversationId,
            ),
        )
        db.herStudyDao().upsertProject(
            HerProjectEntity(
                id = "project-$conversationId", title = "p", kind = "k", goal = "g", status = "active",
                createdAt = 1, updatedAt = 1, conversationId = conversationId,
            ),
        )
        db.beliefDao().insertEvidence(
            MemoryEvidenceEntity(
                memoryId = n.toInt(), polarity = 1, channel = "said", independenceKey = "said:$conversationId",
                weight = 1.0, sourceConversationId = conversationId, atMs = 1,
            ),
        )
        db.behaviorDao().insert(
            BehaviorEventEntity(dedupeKey = "event-$conversationId", kind = "did", atMs = 1, sourceConversationId = conversationId),
        )
    }

    @Test
    fun `deleting a conversation removes or unlinks every row that names it`() = runBlocking {
        seed("gone", 1)
        seed("kept", 2)

        purgeConversationLinks(db, "gone")

        assertNull(db.researchRunDao().getById("research-gone"))
        assertNull(db.videoGenTaskDao().getById("video-gone"))
        assertNull(db.artifactDao().getById("artifact-gone"))
        assertNull(db.cronApprovalDao().getById("approval-gone"))
        assertEquals(emptyList<RoomTaskEntity>(), db.roomTaskDao().boardOnce("gone"))
        assertNull(db.telegramChatDao().getByConversationId("gone"))
        // History and projects survive, without the link.
        assertNull(db.scheduledJobRunDao().getById("run-gone")!!.conversationId)
        assertNull(db.herStudyDao().projectById("project-gone")!!.conversationId)
        // v63 - memory evidence and say-do events keep their rows and lose the link.
        assertNull(db.beliefDao().evidenceFor(1).single().sourceConversationId)
        assertNull(db.behaviorDao().getByDedupeKey("event-gone")!!.sourceConversationId)

        // Other conversations are untouched.
        assertNotNull(db.researchRunDao().getById("research-kept"))
        assertNotNull(db.videoGenTaskDao().getById("video-kept"))
        assertNotNull(db.artifactDao().getById("artifact-kept"))
        assertNotNull(db.cronApprovalDao().getById("approval-kept"))
        assertEquals(1, db.roomTaskDao().boardOnce("kept").size)
        assertNotNull(db.telegramChatDao().getByConversationId("kept"))
        assertEquals("kept", db.scheduledJobRunDao().getById("run-kept")!!.conversationId)
        assertEquals("kept", db.herStudyDao().projectById("project-kept")!!.conversationId)
        assertEquals("kept", db.beliefDao().evidenceFor(2).single().sourceConversationId)
        assertEquals("kept", db.behaviorDao().getByDedupeKey("event-kept")!!.sourceConversationId)
    }

    @Test
    fun `a binned room keeps its board`() = runBlocking {
        seed("binned", 1)
        db.roomClaimDao().insert(
            RoomClaimEntity(id = "claim-binned", conversationId = "binned", kind = "claim", text = "c", author = null, source = null, status = "stated", createdAtMs = 1, updatedAtMs = 1),
        )

        purgeConversationLinks(db, "binned", keepRoomBoard = true)

        // Restore brings the room back, so its task board and claims wait with it.
        assertEquals(1, db.roomTaskDao().boardOnce("binned").size)
        assertEquals(1, db.roomClaimDao().claimsOnce("binned").size)
        // Everything else goes as with any delete.
        assertNull(db.researchRunDao().getById("research-binned"))
        assertNull(db.telegramChatDao().getByConversationId("binned"))
        assertNull(db.scheduledJobRunDao().getById("run-binned")!!.conversationId)
    }
}
