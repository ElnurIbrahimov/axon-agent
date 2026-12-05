package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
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
 * Audit 2026-10-18 P2.4.2 - Robolectric pilot. Round 46 batched the conversation read path
 * (one `IN` query instead of one query per conversation) but the shape could only be pinned
 * at source level: the JVM suite has no Android runtime, so Room could not run. This test
 * runs the real DAO against an in-memory database and asserts the batched query contract.
 *
 * SDK 34 keeps the android-all jar inside Robolectric's supported range while compiling
 * against 37; the DAO code under test uses no API newer than that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MessageNodeDaoRobolectricTest {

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

    @Test
    fun `the batched node query returns every requested conversation in index order`() = runBlocking {
        val conversationDao = db.conversationDao()
        val nodeDao = db.messageNodeDao()

        conversationDao.insert(conversation("c1"))
        conversationDao.insert(conversation("c2"))
        conversationDao.insert(conversation("c3"))

        nodeDao.insertAll(
            listOf(
                node("n1", "c1", 0),
                node("n2", "c1", 1),
                node("n3", "c2", 0),
                node("n4", "c3", 0),
            ),
        )

        val rows = nodeDao.getNodesOfConversations(listOf("c1", "c2"))

        assertEquals(listOf("n1", "n2", "n3"), rows.map { it.id })
        assertTrue("no c3 rows may leak into the batch", rows.none { it.conversationId == "c3" })
        // Ordering is per conversation, ascending by node_index (the IN query's ORDER BY).
        assertEquals(listOf(0, 1, 0), rows.map { it.nodeIndex })
    }

    @Test
    fun `an empty id list short-circuits to an empty result instead of querying`() = runBlocking {
        // Room's IN () is invalid SQL; the repository only calls this with non-empty ids, and
        // the DAO is expected to stay safe if that ever changes.
        assertTrue(db.messageNodeDao().getNodesOfConversations(emptyList()).isEmpty())
    }

    @Test
    fun `a chat loads only the messages shown, and its stashed versions separately`() = runBlocking {
        val nodeDao = db.messageNodeDao()
        db.conversationDao().insert(conversation("c1"))
        nodeDao.insertAll(
            listOf(
                node("n1", "c1", 0).copy(branched = true),
                node("s1", "c1", 0).copy(branchOwner = "old-version"),
                node("s2", "c1", 1).copy(branchOwner = "old-version"),
                node("n2", "c1", 1),
            ),
        )

        assertEquals(listOf("n1", "n2"), nodeDao.getNodesOfConversationPaged("c1", 10, 0).map { it.id })
        assertEquals(listOf("n1", "n2"), nodeDao.getNodesOfConversation("c1").map { it.id })
        assertEquals(listOf("s1", "s2"), nodeDao.getStashedNodesOfConversationPaged("c1", 10, 0).map { it.id })
        val fingerprints = nodeDao.nodeFingerprints("c1").associateBy { it.id }
        assertEquals(4, fingerprints.size)
        assertEquals("old-version", fingerprints.getValue("s2").branchOwner)
        assertTrue(fingerprints.getValue("n1").branched)
    }

    private fun conversation(id: String) = ConversationEntity(
        id = id,
        assistantId = "a1",
        title = id,
        nodes = "[]",
        createAt = 1_000L,
        updateAt = 1_000L,
        chatSuggestions = "[]",
        isPinned = false,
    )

    private fun node(id: String, conversationId: String, index: Int) = MessageNodeEntity(
        id = id,
        conversationId = conversationId,
        nodeIndex = index,
        messages = "[]",
        selectIndex = 0,
    )
}
