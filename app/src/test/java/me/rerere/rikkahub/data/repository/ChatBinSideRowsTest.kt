package me.rerere.rikkahub.data.repository

import android.app.Application
import android.database.Cursor
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.data.favorite.FavoriteReclaim
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * "Recently deleted" brings a chat back whole: its saved artifacts, research reports, video tasks,
 * stars, compaction summary and Telegram binding wait with it in the bin and return with it. They
 * used to be hard-deleted with the chat, so a restore (or an Undo) brought back the messages alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatBinSideRowsTest {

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

    @Test
    fun `every side row waits in the bin and comes back column for column`() = runBlocking {
        seedChat(CHAT)
        val before = sideRows(CHAT)
        assertEquals("the test covers every table the bin keeps", ChatBinLinks.TABLES.toSet(), before.keys)
        before.forEach { (table, rows) -> assertEquals("$table seeded", 1, rows.size) }

        deleteIntoBin(CHAT)

        sideRows(CHAT).forEach { (table, rows) -> assertEquals("$table holds nothing of a binned chat", 0, rows.size) }
        assertEquals(6L, count("SELECT count(*) FROM chat_bin_link WHERE conversation_id = ?", CHAT))

        assertEquals(CHAT, store.putBack(CHAT) { id -> chat(id) })

        assertEquals(before, sideRows(CHAT))
        assertEquals("the bin keeps no copy once it is back", 0L, count("SELECT count(*) FROM chat_bin_link"))
    }

    @Test
    fun `deleting the entry for good drops its side rows`() = runBlocking {
        seedChat(CHAT)
        deleteIntoBin(CHAT)

        store.forget(CHAT)

        assertEquals(0L, count("SELECT count(*) FROM chat_bin_link"))
        sideRows(CHAT).forEach { (table, rows) -> assertEquals(table, 0, rows.size) }
    }

    @Test
    fun `a chat back beside a live twin takes its stars and summary to the new ids`() = runBlocking {
        seedChat(CHAT)
        deleteIntoBin(CHAT)
        // The id lives again, holding a node with the same id: the binned chat comes back beside it.
        db.conversationDao().insert(chat(CHAT, title = "Live one"))
        db.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = NODE, conversationId = CHAT, nodeIndex = 0, messages = QUESTION, selectIndex = 0)))

        val target = store.putBack(CHAT) { id -> chat(id) }!!

        assertNotEquals(CHAT, target)
        val node = db.messageNodeDao().getNodesOfConversation(target).single().id
        assertNotEquals("the clashing node came back under a fresh id", NODE, node)
        val star = rows("SELECT * FROM favorites WHERE instr(ref_key, ?) = 1", "node:$target:").single()
        assertEquals("node:$target:$node", star["ref_key"])
        assertEquals("node:$target:$node", star["id"])
        assertTrue(star["ref_json"].toString(), star["ref_json"] == """{"conversationId":"$target","nodeId":"$node"}""")
        val summary = rows("SELECT * FROM conversation_compaction WHERE conversation_id = ?", target).single()
        assertEquals(node, summary["tail_start_node_id"])
        assertEquals(node, summary["source_end_node_id"])
        assertEquals("They planned Baku.", summary["summary"])
        for ((table, column) in listOf("artifacts" to "conversation_id", "ResearchRunEntity" to "conversationId", "VideoGenTaskEntity" to "conversationId", "telegram_chats" to "conversationId")) {
            assertEquals(table, 1, rows("SELECT * FROM `$table` WHERE $column = ?", target).size)
        }
        assertEquals("the live twin keeps its own (no) side rows", 0, rows("SELECT * FROM artifacts WHERE conversation_id = ?", CHAT).size)
    }

    @Test
    fun `a Telegram chat bound to a newer conversation meanwhile keeps that binding`() = runBlocking {
        seedChat(CHAT)
        deleteIntoBin(CHAT)
        db.conversationDao().insert(chat(NEWER, title = "From Telegram"))
        db.telegramChatDao().upsert(TelegramChatEntity(chatId = TELEGRAM_CHAT, conversationId = NEWER, createdAtMs = 5_000, lastMessageAtMs = 6_000))

        store.putBack(CHAT) { id -> chat(id) }

        assertEquals(NEWER, rows("SELECT * FROM telegram_chats WHERE chatId = ?", TELEGRAM_CHAT.toString()).single()["conversationId"])
        assertEquals("the rest comes back", 1, rows("SELECT * FROM artifacts WHERE conversation_id = ?", CHAT).size)
    }

    @Test
    fun `research the delete stopped comes back failed, a video still rendering keeps its status`() = runBlocking {
        for ((research, video) in listOf(
            ResearchRunEntity.STATUS_RUNNING to VideoGenTaskEntity.STATUS_RUNNING,
            ResearchRunEntity.STATUS_PLANNED to VideoGenTaskEntity.STATUS_PENDING,
        )) {
            seedChat(CHAT, researchStatus = research, videoStatus = video)
            deleteIntoBin(CHAT)

            store.putBack(CHAT) { id -> chat(id) }

            val run = rows("SELECT * FROM ResearchRunEntity WHERE conversationId = ?", CHAT).single()
            assertEquals(research, ResearchRunEntity.STATUS_FAILED, run["status"])
            assertEquals("interrupted", run["error"])
            assertEquals("# Report", run["reportMd"])
            // The provider job goes on: the chat's return polls it again (ChatBinWholeScenarioTest).
            val task = rows("SELECT * FROM VideoGenTaskEntity WHERE conversationId = ?", CHAT).single()
            assertEquals(video, video, task["status"])
            assertEquals(null, task["error"])
            clear(CHAT)
        }
    }

    @Test
    fun `a chat deleted twice keeps the older copy's star and summary on its renamed node`() = runBlocking {
        seedChat(CHAT)
        deleteIntoBin(CHAT)
        // The same chat comes back from a backup under its id, with the same node, and is deleted again.
        db.conversationDao().insert(chat(CHAT, title = "From the backup"))
        db.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = NODE, conversationId = CHAT, nodeIndex = 0, messages = QUESTION, selectIndex = 0)))
        deleteIntoBin(CHAT)
        val older = db.chatBinDao().expiredIds(Long.MAX_VALUE).single { it != CHAT }

        assertEquals(older, store.putBack(older) { id -> chat(id) })

        val node = db.messageNodeDao().getNodesOfConversation(older).single().id
        assertNotEquals("the older copy's node was renamed beside its twin", NODE, node)
        val star = rows("SELECT * FROM favorites WHERE instr(ref_key, ?) = 1", "node:$older:").single()
        assertEquals("node:$older:$node", star["ref_key"])
        assertTrue(star["ref_json"].toString(), star["ref_json"] == """{"conversationId":"$older","nodeId":"$node"}""")
        val summary = rows("SELECT * FROM conversation_compaction WHERE conversation_id = ?", older).single()
        assertEquals(node, summary["tail_start_node_id"])
        assertEquals(node, summary["source_end_node_id"])
    }

    /** Leaves nothing of [id] behind, live or binned, for the next round of a test. */
    private suspend fun clear(id: String) {
        db.withTransaction {
            db.conversationDao().delete(chat(id))
            purgeConversationLinks(db, id)
        }
        store.forget(id)
    }

    private fun chat(id: String, title: String = "Trip to Baku") = ConversationEntity(
        id = id, assistantId = ASSISTANT, title = title, nodes = "[]", createAt = 1_000L, updateAt = 2_000L,
        chatSuggestions = "[]", isPinned = false,
    )

    private fun entry(id: String) = ChatBinEntity(
        conversationId = id, assistantId = ASSISTANT, assistantName = "Aura", title = "Trip to Baku",
        messageCount = 1, conversationJson = "{}", fileUrls = "[]", deletedAt = NOW, reason = ChatBinReason.DELETED.wire,
    )

    private suspend fun seedChat(
        id: String,
        researchStatus: String = ResearchRunEntity.STATUS_SUCCEEDED,
        videoStatus: String = VideoGenTaskEntity.STATUS_SUCCEEDED,
    ) {
        db.conversationDao().insert(chat(id))
        db.messageNodeDao().insertAll(listOf(MessageNodeEntity(id = NODE, conversationId = id, nodeIndex = 0, messages = QUESTION, selectIndex = 0)))
        db.artifactDao().upsert(
            ArtifactEntity(
                id = "artifact-1", title = "Budget sheet", kind = "html", content = "<table></table>", contentHash = "h1",
                source = "run_js:budget", conversationId = id, pinned = true, chainKey = "Budget sheet", createdAt = 1_000, updatedAt = 2_000,
            ),
        )
        db.researchRunDao().insert(
            ResearchRunEntity(
                id = "run-1", question = "Where to stay in Baku?", status = researchStatus, reportMd = "# Report",
                sourcesJson = "[]", conversationId = id, createdAt = 1_000, updatedAt = 2_000,
            ),
        )
        db.videoGenTaskDao().insert(
            VideoGenTaskEntity(
                id = "video-1", provider = "veo", taskId = "remote-1", modelId = "veo-3", prompt = "Sunset over the Caspian",
                paramsJson = "{}", status = videoStatus, progress = 100, localPath = "/files/videos/v.mp4",
                conversationId = id, createdAt = 1_000, updatedAt = 2_000, notified = true,
            ),
        )
        val key = "node:$id:$NODE"
        db.favoriteDao().upsert(
            FavoriteEntity(
                id = key, type = "node", refKey = key, refJson = """{"conversationId":"$id","nodeId":"$NODE"}""",
                snapshotJson = "", metaJson = """{"title":"Trip to Baku"}""", createdAt = 1_000, updatedAt = 1_000,
            ),
        )
        db.conversationCompactionDao().upsert(
            ConversationCompactionEntity(
                conversationId = id, summary = "They planned Baku.", tailStartNodeId = NODE, sourceEndNodeId = NODE,
                summaryModelId = "model-1", isAuto = true, sourceTokenEstimate = 1_200, createdAt = 1_000,
            ),
        )
        db.telegramChatDao().upsert(TelegramChatEntity(chatId = TELEGRAM_CHAT, conversationId = id, createdAtMs = 1_000, lastMessageAtMs = 2_000))
    }

    /** What ConversationRepository.deleteConversation does for a chat he deletes himself. */
    private suspend fun deleteIntoBin(id: String) {
        db.withTransaction {
            store.keep(entry(id))
            db.conversationDao().delete(chat(id))
            purgeConversationLinks(db, id, keepRoomBoard = true)
        }
        FavoriteReclaim.forConversation(db.favoriteDao(), id)
    }

    /** Every side row that names [id], per table the bin keeps, as SQLite holds it. */
    private fun sideRows(id: String): Map<String, List<Map<String, Any?>>> = mapOf(
        "artifacts" to rows("SELECT * FROM artifacts WHERE conversation_id = ?", id),
        "ResearchRunEntity" to rows("SELECT * FROM ResearchRunEntity WHERE conversationId = ?", id),
        "VideoGenTaskEntity" to rows("SELECT * FROM VideoGenTaskEntity WHERE conversationId = ?", id),
        "telegram_chats" to rows("SELECT * FROM telegram_chats WHERE conversationId = ?", id),
        "conversation_compaction" to rows("SELECT * FROM conversation_compaction WHERE conversation_id = ?", id),
        "favorites" to rows("SELECT * FROM favorites WHERE instr(ref_key, ?) = 1", "node:$id:"),
    )

    private fun rows(sql: String, vararg args: String): List<Map<String, Any?>> =
        db.query(SimpleSQLiteQuery(sql, args)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        (0 until c.columnCount).associate { i ->
                            c.getColumnName(i) to when (c.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> null
                                Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                                Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                                else -> c.getString(i)
                            }
                        },
                    )
                }
            }
        }

    private fun count(sql: String, vararg args: String): Long =
        db.query(SimpleSQLiteQuery(sql, args)).use { c -> c.moveToFirst(); c.getLong(0) }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val ASSISTANT = "b6f1c0de-5a0c-4d6e-9a43-2f7d1c9e8a01"
        const val CHAT = "7d3c6a52-0c1e-4f53-9d55-3f0e8b1d2a10"
        const val NEWER = "4b1e9f20-6a3d-4c8e-8f21-9d0c7b5e3a44"
        const val NODE = "0c9e8d7f-1a2b-4c3d-8e9f-0a1b2c3d4e5f"
        const val TELEGRAM_CHAT = 777_000_123L
        const val QUESTION = """[{"id":"u1","role":"user","parts":[{"type":"text","text":"Where should I stay?"}]}]"""
    }
}
