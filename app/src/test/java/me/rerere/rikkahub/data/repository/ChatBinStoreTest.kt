package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * "Recently deleted" chats: a delete parks the header and every node row (shown and stashed) in
 * the bin inside its own transaction, and a restore puts them back unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatBinStoreTest {

    private lateinit var db: AppDatabase
    private lateinit var store: ChatBinStore

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = ChatBinStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun chat(id: String, title: String = "Trip to Baku") = ConversationEntity(
        id = id, assistantId = ASSISTANT, title = title, nodes = "[]", createAt = 1_000L, updateAt = 2_000L,
        chatSuggestions = "[]", isPinned = false,
    )

    private val nodes = listOf(
        MessageNodeEntity(id = "n0", conversationId = CHAT, nodeIndex = 0, messages = QUESTION, selectIndex = 0),
        MessageNodeEntity(id = "n1", conversationId = CHAT, nodeIndex = 1, messages = ANSWERS, selectIndex = 1, branched = true),
        // A stashed later message of the first answer version.
        MessageNodeEntity(id = "n2", conversationId = CHAT, nodeIndex = 2, messages = STASHED, selectIndex = 0, branchOwner = "a1"),
    )

    private fun entry(id: String = CHAT, deletedAt: Long = NOW, fileUrls: String = "[]", title: String = "Trip to Baku") = ChatBinEntity(
        conversationId = id, assistantId = ASSISTANT, assistantName = "Aura", title = title,
        messageCount = 2, conversationJson = "{}", fileUrls = fileUrls, deletedAt = deletedAt,
        reason = ChatBinReason.DELETED.wire,
    )

    /** What ConversationRepository.deleteConversation does for a binned chat. */
    private suspend fun deleteIntoBin(entity: ConversationEntity, bin: ChatBinEntity = entry(entity.id)) {
        db.withTransaction {
            store.keep(bin)
            db.conversationDao().delete(entity)
            purgeConversationLinks(db, entity.id, keepRoomBoard = true)
        }
    }

    @Test
    fun `a deleted chat keeps every version in the bin and comes back whole`() = runBlocking {
        db.conversationDao().insert(chat(CHAT))
        db.messageNodeDao().insertAll(nodes)

        deleteIntoBin(chat(CHAT))

        assertNull(db.conversationDao().getConversationById(CHAT))
        assertEquals(emptyList<MessageNodeEntity>(), allNodes(CHAT))
        assertEquals(setOf("n0", "n1", "n2"), db.chatBinDao().nodeIds(CHAT).toSet())

        val target = store.putBack(CHAT) { id -> chat(id) }

        assertEquals(CHAT, target)
        assertEquals("Trip to Baku", db.conversationDao().getConversationById(CHAT)!!.title)
        assertEquals(nodes.sortedBy { it.id }, allNodes(CHAT).sortedBy { it.id })
        assertNull(db.chatBinDao().byId(CHAT))
        assertEquals(emptyList<String>(), db.chatBinDao().nodeIds(CHAT))
    }

    @Test
    fun `a chat whose id is in use again comes back beside it, not over it`() = runBlocking {
        db.conversationDao().insert(chat(CHAT))
        db.messageNodeDao().insertAll(nodes)
        deleteIntoBin(chat(CHAT))
        // The same id lives again (an undo, a merge from a backup) with its own message.
        db.conversationDao().insert(chat(CHAT, title = "Live one"))
        db.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = "live", conversationId = CHAT, nodeIndex = 0, messages = QUESTION, selectIndex = 0)))

        val target = store.putBack(CHAT) { id -> chat(id) }!!

        assertNotEquals(CHAT, target)
        assertEquals("Live one", db.conversationDao().getConversationById(CHAT)!!.title)
        assertEquals(listOf("live"), allNodes(CHAT).map { it.id })
        val restored = allNodes(target).sortedBy { it.nodeIndex }
        assertEquals("Trip to Baku", db.conversationDao().getConversationById(target)!!.title)
        assertEquals(nodes.map { it.messages }, restored.map { it.messages })
        assertEquals(nodes.map { it.branchOwner }, restored.map { it.branchOwner })
        assertEquals(nodes.map { it.branched }, restored.map { it.branched })
        assertTrue("fresh node ids", restored.none { it.id in setOf("n0", "n1", "n2") })
        assertNull(db.chatBinDao().byId(CHAT))
    }

    @Test
    fun `the room board stays while the room is binned and goes when the entry does`() = runBlocking {
        db.conversationDao().insert(chat(CHAT))
        seedBoard(CHAT)

        deleteIntoBin(chat(CHAT))
        assertEquals(1, db.roomTaskDao().boardOnce(CHAT).size)
        assertEquals(1, db.roomClaimDao().claimsOnce(CHAT).size)

        store.forget(CHAT)
        assertEquals(emptyList<RoomTaskEntity>(), db.roomTaskDao().boardOnce(CHAT))
        assertEquals(emptyList<RoomClaimEntity>(), db.roomClaimDao().claimsOnce(CHAT))
    }

    @Test
    fun `an undone delete keeps the room board when its entry is forgotten`() = runBlocking {
        db.conversationDao().insert(chat(CHAT))
        seedBoard(CHAT)
        deleteIntoBin(chat(CHAT))
        // Undo puts the row back first, then forgets the entry.
        db.conversationDao().insert(chat(CHAT))

        store.forget(CHAT)

        assertNull(db.chatBinDao().byId(CHAT))
        assertEquals(1, db.roomTaskDao().boardOnce(CHAT).size)
        assertEquals(1, db.roomClaimDao().claimsOnce(CHAT).size)
    }

    @Test
    fun `a second delete of the same id keeps the older entry beside it`() = runBlocking {
        db.conversationDao().insert(chat(CHAT))
        db.messageNodeDao().insertAll(nodes)
        deleteIntoBin(chat(CHAT), entry(fileUrls = """["file:///old.png"]"""))
        // A twin under the same id (imported from a backup) shares a node id with the binned copy.
        db.conversationDao().insert(chat(CHAT, title = "Twin"))
        db.messageNodeDao().insertAll(
            listOf(
                MessageNodeEntity(id = "n0", conversationId = CHAT, nodeIndex = 0, messages = STASHED, selectIndex = 0),
                MessageNodeEntity(id = "t1", conversationId = CHAT, nodeIndex = 1, messages = QUESTION, selectIndex = 0),
            ),
        )

        deleteIntoBin(chat(CHAT, title = "Twin"), entry(fileUrls = """["file:///twin.png"]""", title = "Twin"))

        val twin = db.chatBinDao().byId(CHAT)!!
        assertEquals("Twin", twin.title)
        assertEquals("""["file:///twin.png"]""", twin.fileUrls)
        assertEquals(listOf(STASHED, QUESTION), binNodes(CHAT).sortedBy { it.nodeIndex }.map { it.messages })
        val older = db.chatBinDao().expiredIds(Long.MAX_VALUE).single { it != CHAT }
        assertEquals("Trip to Baku", db.chatBinDao().byId(older)!!.title)
        assertEquals("""["file:///old.png"]""", db.chatBinDao().byId(older)!!.fileUrls)
        assertEquals(nodes.map { it.messages }, binNodes(older).sortedBy { it.nodeIndex }.map { it.messages })

        // Both come back whole.
        val back = store.putBack(older) { id -> chat(id) }!!
        assertEquals(nodes.map { it.messages }, allNodes(back).sortedBy { it.nodeIndex }.map { it.messages })
        assertEquals(nodes.map { it.branchOwner }, allNodes(back).sortedBy { it.nodeIndex }.map { it.branchOwner })
        assertEquals(CHAT, store.putBack(CHAT) { id -> chat(id, title = "Twin") })
        assertEquals(listOf(STASHED, QUESTION), allNodes(CHAT).sortedBy { it.nodeIndex }.map { it.messages })
    }

    @Test
    fun `only entries older than 30 days are due`() = runBlocking {
        val day = 24L * 60 * 60 * 1000
        store.keep(entry("old", deletedAt = NOW - 31 * day))
        store.keep(entry("recent", deletedAt = NOW - 29 * day))

        assertEquals(listOf("old"), store.expiredIds(NOW))
    }

    @Test
    fun `a file only a binned chat uses still counts as used`() = runBlocking {
        val photo = "file:///data/user/0/app/files/upload/photo.png"
        val withPhoto = """[{"id":"u1","role":"user","parts":[{"type":"image","url":"$photo"}]}]"""
        db.conversationDao().insert(chat(CHAT))
        db.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = "n0", conversationId = CHAT, nodeIndex = 0, messages = withPhoto, selectIndex = 0)))
        assertTrue(photo in referencedFileUrls(db, listOf(photo)))

        deleteIntoBin(chat(CHAT), entry(fileUrls = """["$photo"]"""))

        assertTrue("the bin still needs it", photo in referencedFileUrls(db, listOf(photo)))
        assertEquals(listOf(photo), store.forget(CHAT))
        assertFalse(photo in referencedFileUrls(db, listOf(photo)))
    }

    @Test
    fun `many files asked at once get the answer each gets alone`() = runBlocking {
        // More live files than one query takes, files only the bin holds, unused ones, a longer
        // name that starts like a live one, and names with quotes in them.
        val live = (1..450).map { "$UPLOADS/sam-$it.png" } + "$UPLOADS/dana's \"best\" shot.png"
        val binned = listOf("$IMAGES/leonie-1.jpg", "$VIDEOS/leonie-2.mp4")
        val unused = (1..30).map { "$UPLOADS/unused-$it.png" } +
            listOf("$UPLOADS/sam-1.png.old", "$UPLOADS/dana's \"other\" shot.png", "content://media/external/images/7")
        db.conversationDao().insert(chat(CHAT))
        db.messageNodeDao().insertAll(live.chunked(50).mapIndexed { i, urls -> imageNode("live-$i", CHAT, i, urls) })
        db.conversationDao().insert(chat(OTHER_CHAT))
        db.messageNodeDao().insertAll(listOf(imageNode("gone-0", OTHER_CHAT, 0, binned)))
        deleteIntoBin(chat(OTHER_CHAT))
        val all = live + binned + unused

        val found = referencedFileUrls(db, all)

        assertEquals((live + binned).toSet(), found)
        all.forEach { url -> assertEquals(url, pointedAtAlone(url), url in found) }
        for (url in listOf(live.last(), binned.first(), unused.last(), "$UPLOADS/dana's \"other\" shot.png")) {
            assertEquals(url, url in found, url in referencedFileUrls(db, listOf(url)))
        }
        assertEquals(emptySet<String>(), referencedFileUrls(db, emptyList()))
    }

    /** One message showing [urls] as pictures, each url written as the app writes it. */
    private fun imageNode(id: String, chatId: String, index: Int, urls: List<String>): MessageNodeEntity {
        val parts = urls.joinToString(",") { """{"type":"image","url":${JsonInstant.encodeToString(it)}}""" }
        return MessageNodeEntity(
            id = id, conversationId = chatId, nodeIndex = index, selectIndex = 0,
            messages = """[{"id":"$id","role":"user","parts":[$parts]}]""",
        )
    }

    /** The one-file-at-a-time check the batched lookup replaced: the url's JSON text in any row. */
    private fun pointedAtAlone(url: String): Boolean = listOf("message_node", "chat_bin_node").any { table ->
        db.query(SimpleSQLiteQuery("SELECT EXISTS(SELECT 1 FROM $table WHERE instr(messages, ?) > 0)", arrayOf(JsonInstant.encodeToString(url))))
            .use { c -> c.moveToFirst() && c.getInt(0) == 1 }
    }

    /** A bin entry's rows. */
    private suspend fun binNodes(id: String) = db.query(
        androidx.sqlite.db.SimpleSQLiteQuery("SELECT id, node_index, messages FROM chat_bin_node WHERE conversation_id = ?", arrayOf(id)),
    ).use { c -> buildList { while (c.moveToNext()) add(BinNode(c.getString(0), c.getInt(1), c.getString(2))) } }

    private data class BinNode(val id: String, val nodeIndex: Int, val messages: String)

    /** Shown and stashed rows alike. */
    private suspend fun allNodes(id: String) = db.messageNodeDao().getNodesOfConversations(listOf(id))

    private suspend fun seedBoard(id: String) {
        db.roomTaskDao().upsert(
            RoomTaskEntity(id = "task-$id", conversationId = id, title = "t", status = "open", createdAtMs = 1, updatedAtMs = 1),
        )
        db.roomClaimDao().insert(
            RoomClaimEntity(id = "claim-$id", conversationId = id, kind = "claim", text = "c", author = null, source = null, status = "stated", createdAtMs = 1, updatedAtMs = 1),
        )
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val ASSISTANT = "b6f1c0de-5a0c-4d6e-9a43-2f7d1c9e8a01"
        const val CHAT = "7d3c6a52-0c1e-4f53-9d55-3f0e8b1d2a10"
        const val OTHER_CHAT = "4b1e9f20-6a3d-4c8e-8f21-9d0c7b5e3a44"
        const val UPLOADS = "file:///app/files/upload"
        const val IMAGES = "file:///app/files/images"
        const val VIDEOS = "file:///app/files/videos"
        const val QUESTION = """[{"id":"u1","role":"user","parts":[{"type":"text","text":"Where should I stay?"}]}]"""
        const val ANSWERS = """[{"id":"a1","role":"assistant","parts":[{"type":"text","text":"Old town."}]},""" +
            """{"id":"a2","role":"assistant","parts":[{"type":"text","text":"Near the boulevard."}]}]"""
        const val STASHED = """[{"id":"u2","role":"user","parts":[{"type":"text","text":"And food?"}]}]"""
    }
}
