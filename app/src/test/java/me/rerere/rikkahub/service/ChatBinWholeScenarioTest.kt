package me.rerere.rikkahub.service

import android.app.Application
import android.database.Cursor
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.sqlite.db.SimpleSQLiteQuery
import kotlinx.coroutines.delay
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.entity.ArtifactEntity
import me.rerere.rikkahub.data.db.entity.ConversationCompactionEntity
import me.rerere.rikkahub.data.db.entity.FavoriteEntity
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.testsupport.TestWorkManager
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.videogen.VideoGenPollWorker
import me.rerere.rikkahub.ui.pages.chat.ChatDrawerVM
import kotlin.uuid.Uuid
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A chat he deletes comes back whole through the drawer's Undo and through "Recently deleted":
 * the messages, and every side row the bin keeps (saved artifact, research report, video task,
 * star, compaction summary, Telegram binding). "Delete forever" drops them for good.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatBinWholeScenarioTest {

    private var rig: ChatEngineRig? = null
    private val viewModels = ViewModelStore()

    @After
    fun tearDown() {
        viewModels.clear()
        rig?.close()
    }

    private fun drawer(rig: ChatEngineRig): ChatDrawerVM = ViewModelProvider(
        viewModels,
        viewModelFactory {
            initializer {
                ChatDrawerVM(rig.app, rig.settings, rig.repo, rig.koin.get(), rig.service, SavedStateHandle(), rig.koin.get(), rig.koin.get())
            }
        },
    )[ChatDrawerVM::class.java]

    @Test
    fun `Undo brings back every side row`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = drawer(rig)
        val id = seededChat(rig)
        val before = sideRows(rig, id)
        before.forEach { (table, rows) -> assertEquals("$table seeded", 1, rows.size) }

        assertTrue(rig.drive { vm.deleteChat(rig.persisted(id)!!) })
        sideRows(rig, id).forEach { (table, rows) -> assertEquals("$table empty while binned", 0, rows.size) }

        var back: Uuid? = null
        rig.drive { vm.undoDelete { back = it } }
        rig.drive(timeoutMs = 10_000) { while (back == null) delay(10) }

        assertEquals(id, back)
        assertEquals(before, sideRows(rig, id))
    }

    @Test
    fun `Recently deleted brings back every side row and Delete forever drops them`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = drawer(rig)
        val id = seededChat(rig)
        val before = sideRows(rig, id)

        assertTrue(rig.drive { vm.deleteChat(rig.persisted(id)!!) })
        assertEquals(id, rig.drive { rig.service.restoreFromBin(id) })
        assertEquals(before, sideRows(rig, id))

        assertTrue(rig.drive { vm.deleteChat(rig.persisted(id)!!) })
        rig.drive { rig.service.deleteFromBinForever(id) }

        assertEquals(0L, rig.db.query(SimpleSQLiteQuery("SELECT count(*) FROM chat_bin_link")).use { it.moveToFirst(); it.getLong(0) })
        sideRows(rig, id).forEach { (table, rows) -> assertEquals("$table gone for good", 0, rows.size) }
    }

    @Test
    fun `a video still rendering comes back rendering and is polled again`() {
        val rig = ChatEngineRig().also { rig = it }
        val vm = drawer(rig)
        val id = rig.newChat(listOf(UIMessage.user("Make a video of the Caspian"), UIMessage.assistant("Rendering it now.")))
        rig.drive {
            rig.db.videoGenTaskDao().insert(
                VideoGenTaskEntity(
                    id = "video-rendering", provider = "veo", taskId = "remote-7", modelId = "veo-3", prompt = "Sunset over the Caspian",
                    paramsJson = "{}", status = VideoGenTaskEntity.STATUS_RUNNING, conversationId = id.toString(), createdAt = 1_000, updatedAt = 2_000,
                ),
            )
        }

        assertTrue(rig.drive { vm.deleteChat(rig.persisted(id)!!) })
        assertEquals(id, rig.drive { rig.service.restoreFromBin(id) })

        assertEquals(VideoGenTaskEntity.STATUS_RUNNING, rig.drive { rig.db.videoGenTaskDao().getById("video-rendering") }?.status)
        val polls = TestWorkManager.infos(rig.app, VideoGenPollWorker.workName("video-rendering"))
        assertEquals("the poll is enqueued again", 1, polls.size)
    }

    /** A chat with one of each side row the bin keeps. */
    private fun seededChat(rig: ChatEngineRig): Uuid {
        val id = rig.newChat(listOf(UIMessage.user("Where should we stay in Baku?"), UIMessage.assistant("The old town.")))
        val chat = id.toString()
        val node = rig.persisted(id)!!.messageNodes.first().id.toString()
        rig.drive {
            rig.db.artifactDao().upsert(
                ArtifactEntity(
                    id = "artifact-1", title = "Budget sheet", kind = "html", content = "<table></table>", contentHash = "h1",
                    source = "run_js:budget", conversationId = chat, chainKey = "Budget sheet", createdAt = 1_000, updatedAt = 2_000,
                ),
            )
            rig.db.researchRunDao().insert(
                ResearchRunEntity(
                    id = "run-1", question = "Hotels in Baku?", status = ResearchRunEntity.STATUS_SUCCEEDED, reportMd = "# Report",
                    conversationId = chat, createdAt = 1_000, updatedAt = 2_000,
                ),
            )
            rig.db.videoGenTaskDao().insert(
                VideoGenTaskEntity(
                    id = "video-1", provider = "veo", taskId = "remote-1", modelId = "veo-3", prompt = "Sunset over the Caspian",
                    paramsJson = "{}", status = VideoGenTaskEntity.STATUS_SUCCEEDED, conversationId = chat, createdAt = 1_000, updatedAt = 2_000,
                ),
            )
            val key = "node:$chat:$node"
            rig.db.favoriteDao().upsert(
                FavoriteEntity(
                    id = key, type = "node", refKey = key, refJson = """{"conversationId":"$chat","nodeId":"$node"}""",
                    snapshotJson = "", createdAt = 1_000, updatedAt = 1_000,
                ),
            )
            rig.db.conversationCompactionDao().upsert(
                ConversationCompactionEntity(
                    conversationId = chat, summary = "They planned Baku.", tailStartNodeId = node, sourceEndNodeId = node,
                    summaryModelId = "model-1", isAuto = true, sourceTokenEstimate = 1_200, createdAt = 1_000,
                ),
            )
            rig.db.telegramChatDao().upsert(TelegramChatEntity(chatId = 777L, conversationId = chat, createdAtMs = 1_000, lastMessageAtMs = 2_000))
        }
        return id
    }

    private fun sideRows(rig: ChatEngineRig, id: Uuid): Map<String, List<Map<String, Any?>>> {
        val chat = id.toString()
        return mapOf(
            "artifacts" to rows(rig, "SELECT * FROM artifacts WHERE conversation_id = ?", chat),
            "ResearchRunEntity" to rows(rig, "SELECT * FROM ResearchRunEntity WHERE conversationId = ?", chat),
            "VideoGenTaskEntity" to rows(rig, "SELECT * FROM VideoGenTaskEntity WHERE conversationId = ?", chat),
            "telegram_chats" to rows(rig, "SELECT * FROM telegram_chats WHERE conversationId = ?", chat),
            "conversation_compaction" to rows(rig, "SELECT * FROM conversation_compaction WHERE conversation_id = ?", chat),
            "favorites" to rows(rig, "SELECT * FROM favorites WHERE instr(ref_key, ?) = 1", "node:$chat:"),
        )
    }

    private fun rows(rig: ChatEngineRig, sql: String, arg: String): List<Map<String, Any?>> =
        rig.db.query(SimpleSQLiteQuery(sql, arrayOf(arg))).use { c ->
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
}
