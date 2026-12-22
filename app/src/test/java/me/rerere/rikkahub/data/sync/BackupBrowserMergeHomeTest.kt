package me.rerere.rikkahub.data.sync

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.paging.PagingSource
import androidx.room.Room
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.SentContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.FolderEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.LightConversationEntity
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.ui.pages.backup.browser.AppBrowserSource
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A chat merged from a backup, or from the copy of a damaged database, lands where the sidebar shows
 * it. It used to keep the folder and assistant ids of the old database: with neither here it was in no
 * list, while the app said "Imported". A chat locked only in the archive came back unlocked.
 *
 * Two in-memory databases: the archive's ([staged]) and the app's (the rig's).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupBrowserMergeHomeTest {

    private val rig = ChatEngineRig()
    private val staged = Room.inMemoryDatabaseBuilder(rig.app, AppDatabase::class.java).allowMainThreadQueries().build()
    private val watchers = CoroutineScope(Dispatchers.Unconfined)
    private val here: Uuid = rig.settings.settingsFlow.value.getCurrentAssistant().id
    private val gone = Uuid.parse("70000000-0000-4000-8000-0000000000aa")

    @After
    fun tearDown() {
        watchers.cancel()
        LockedChats.resetForTest()
        staged.close()
        rig.close()
    }

    private fun browser(settings: SettingsStore = rig.settings, waitMs: Long = 10_000L) =
        BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, settings, settingsWaitMs = waitMs)

    /** The archive's file: its settings hold [locked] and [assistants]; the database is [staged]. */
    private fun archive(locked: List<Uuid> = emptyList(), assistants: List<Assistant> = emptyList()): File {
        val settings = JsonObject(
            mapOf(
                "lockedChatIds" to JsonArray(locked.map { JsonPrimitive(it.toString()) }),
                "assistants" to JsonInstant.parseToJsonElement(JsonInstant.encodeToString(ListSerializer(Assistant.serializer()), assistants)),
            ),
        )
        val file = File.createTempFile("merge-", ".zip", rig.app.cacheDir)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            zip.putNextEntry(ZipEntry("settings.json"))
            zip.write(settings.toString().toByteArray())
            zip.closeEntry()
        }
        return file
    }

    /** A chat with one message in the archive's database. */
    private suspend fun archived(chat: Conversation, message: UIMessage = UIMessage.user("Plan the trip")): Uuid {
        staged.conversationDao().insert(rig.repo.conversationToConversationEntity(chat))
        staged.messageNodeDao().insert(
            MessageNodeEntity(
                id = Uuid.random().toString(),
                conversationId = chat.id.toString(),
                nodeIndex = 0,
                messages = JsonInstant.encodeToString(listOf(message)),
                selectIndex = 0,
            ),
        )
        return chat.id
    }

    private suspend fun archivedFolder(assistant: Uuid, name: String): Uuid {
        val id = Uuid.random()
        staged.folderDao().insert(FolderEntity(id = id.toString(), assistantId = assistant.toString(), name = name, createAt = 1L))
        return id
    }

    private fun merge(file: File, vararg ids: Uuid) = rig.drive(timeoutMs = 20_000) {
        browser().mergeConversations(staged, file, ids.map { it.toString() }.toSet())
    }

    private suspend fun PagingSource<Int, LightConversationEntity>.ids(): List<String> {
        val page = load(PagingSource.LoadParams.Refresh(key = null, loadSize = 50, placeholdersEnabled = false))
        return (page as PagingSource.LoadResult.Page).data.map { it.id }
    }

    /** What the sidebar lists for [assistant]: its chats without a folder, and those of each folder it has. */
    private fun sidebar(assistant: Uuid): Set<String> = rig.drive {
        val dao = rig.db.conversationDao()
        val folders = rig.db.folderDao().getFoldersOfAssistant(assistant.toString()).first()
        (dao.getUnfiledConversationsOfAssistantPaging(assistant.toString()).ids() +
            folders.flatMap { dao.getConversationsOfFolderPaging(it.id).ids() }).toSet()
    }

    @Test
    fun `a chat in a folder that is gone here arrives with its folder`() {
        val (folder, id) = rig.drive {
            val folder = archivedFolder(here, "Travel")
            folder to archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Baku", folderId = folder))
        }

        assertEquals(BackupBrowser.ConversationImportSummary(imported = 1, skipped = 0, failed = 0), merge(archive(), id))

        assertEquals(folder, rig.persisted(id)!!.folderId)
        assertEquals("Travel", rig.drive { rig.db.folderDao().getFolderById(folder.toString()) }?.name)
        assertEquals(setOf(id.toString()), sidebar(here))
    }

    @Test
    fun `a folder that is still here keeps its new name`() {
        val (folder, id) = rig.drive {
            val folder = archivedFolder(here, "Travel")
            rig.db.folderDao().insert(FolderEntity(id = folder.toString(), assistantId = here.toString(), name = "Trips", createAt = 1L))
            folder to archived(Conversation(assistantId = here, messageNodes = emptyList(), folderId = folder))
        }

        merge(archive(), id)

        assertEquals("Trips", rig.drive { rig.db.folderDao().getFolderById(folder.toString()) }?.name)
        assertEquals(folder, rig.persisted(id)!!.folderId)
    }

    @Test
    fun `a chat of a deleted assistant arrives under the current one, without its folder and old context`() {
        val id = rig.drive {
            val folder = archivedFolder(gone, "Old")
            archived(
                Conversation(assistantId = gone, messageNodes = emptyList(), folderId = folder),
                UIMessage.user("Plan the trip").copy(sentContext = SentContext("notes of the deleted assistant", base = true)),
            )
        }

        merge(archive(), id)

        val chat = rig.persisted(id)!!
        assertEquals(here, chat.assistantId)
        assertNull(chat.folderId)
        assertEquals("Plan the trip", chat.currentMessages.single().toText())
        assertNull("the old assistant's block is not sent again", chat.currentMessages.single().sentContext)
        assertEquals(setOf(id.toString()), sidebar(here))
    }

    @Test
    fun `an assistant merged along with the chat keeps it`() {
        val dana = Assistant(id = gone, name = "Dana")
        val id = rig.drive { archived(Conversation(assistantId = gone, messageNodes = emptyList())) }
        val file = archive(assistants = listOf(dana))

        // The order the page's merge runs them in.
        assertEquals(1, rig.drive { browser().importAssistants(file, setOf(gone.toString())) })
        merge(file, id)

        assertEquals(gone, rig.persisted(id)!!.assistantId)
    }

    @Test
    fun `assistants picked in a merge go in before its chats`() {
        // The archive holds no database, so the merge stops at the chats: what is here by then went
        // in before them. (Opening a real one needs the phone's SQLite.)
        val dana = Assistant(id = gone, name = "Dana")
        val source = AppBrowserSource(
            BackupBrowser(rig.app, JsonInstant, rig.db, rig.repo, rig.settings, freeSpace = { 1L shl 30 }),
        )

        val merged = rig.drive(timeoutMs = 20_000) {
            runCatching {
                source.merge(
                    archive(assistants = listOf(dana)),
                    conversationIds = setOf(Uuid.random().toString()),
                    assistantIds = setOf(gone.toString()),
                    trustedCopy = false,
                    setAsideFolder = "",
                )
            }
        }

        assertTrue("the chats could not be read", merged.isFailure)
        assertTrue(rig.drive { rig.settings.settingsFlowRaw.first() }.assistants.any { it.id == gone })
    }

    @Test
    fun `a room keeps the members that are still here`() {
        val sam = Assistant(id = Uuid.parse("70000000-0000-4000-8000-0000000000bb"), name = "Sam")
        rig.drive { rig.settings.update { it.copy(assistants = it.assistants + sam) } }
        val id = rig.drive {
            archived(
                Conversation(
                    assistantId = here,
                    messageNodes = emptyList(),
                    participants = listOf(here, gone, sam.id),
                    roomMode = RoomMode.MENTION,
                    roomHostId = gone,
                ),
            )
        }

        merge(archive(), id)

        val room = rig.persisted(id)!!
        assertEquals(listOf(here, sam.id), room.participants)
        assertEquals(RoomMode.MENTION, room.roomMode)
        assertNull("the missing host is replaced by the chat's assistant", room.roomHostId)
        assertEquals(here, room.assistantId)
    }

    @Test
    fun `a chat locked only in the archive is locked before its row is written`() {
        LockedChats.replace(emptySet())
        val (locked, open) = rig.drive {
            archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Doctor results")) to
                archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Recipes"))
        }
        // Whether the chat was already in the database when its lock arrived.
        val rowWhenLocked = mutableListOf<Boolean>()
        watchers.launch {
            LockedChats.ids.collect { ids ->
                if (locked.toString() in ids) {
                    rowWhenLocked += rig.db.openHelper.readableDatabase
                        .query("SELECT 1 FROM conversationentity WHERE id = '$locked'").use { it.moveToFirst() }
                }
            }
        }

        merge(archive(locked = listOf(locked)), locked, open)

        assertEquals(listOf(false), rowWhenLocked.take(1))
        val stored = rig.drive { rig.settings.settingsFlowRaw.first() }.lockedChatIds
        assertEquals("only that one", listOf(locked.toString()), stored)
        assertTrue(LockedChats.isLocked(locked.toString()))
        assertFalse(LockedChats.isLocked(open.toString()))
        assertEquals("Doctor results", rig.persisted(locked)!!.title)
    }

    @Test
    fun `a folder table that cannot be read costs the folder, not the chat`() {
        val id = rig.drive { archived(Conversation(assistantId = here, messageNodes = emptyList(), folderId = Uuid.random())) }
        staged.openHelper.writableDatabase.execSQL("DROP TABLE conversation_folder")

        val summary = merge(archive(), id)

        assertEquals(1, summary.imported)
        assertEquals(0, summary.failed)
        assertNull(rig.persisted(id)!!.folderId)
        assertEquals(setOf(id.toString()), sidebar(here))
    }

    @Test
    fun `the sidebar lists every chat of a merge, and a second merge changes nothing`() {
        val ids = rig.drive {
            val folder = archivedFolder(here, "Travel")
            listOf(
                archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Plain")),
                archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Filed", folderId = folder)),
                archived(Conversation(assistantId = here, messageNodes = emptyList(), title = "Lost folder", folderId = Uuid.random())),
                archived(Conversation(assistantId = gone, messageNodes = emptyList(), title = "Lost assistant")),
            )
        }.toTypedArray()

        assertEquals(4, merge(archive(), *ids).imported)
        assertEquals(ids.map { it.toString() }.toSet(), sidebar(here))

        assertEquals(BackupBrowser.ConversationImportSummary(imported = 0, skipped = 4, failed = 0), merge(archive(), *ids))
        assertEquals(ids.map { it.toString() }.toSet(), sidebar(here))
    }

    @Test
    fun `settings that cannot be read stop the merge instead of moving the chats`() {
        val id = rig.drive { archived(Conversation(assistantId = here, messageNodes = emptyList())) }
        val scope = AppScope()
        val unreadable = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { throw IOException("the key is not ready") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("the key is not ready")
        }
        try {
            val browser = browser(SettingsStore(rig.app, scope, unreadable), waitMs = 300)
            val result = rig.drive(timeoutMs = 20_000) {
                runCatching { browser.mergeConversations(staged, archive(), setOf(id.toString())) }
            }
            assertTrue("the placeholder knows none of his assistants", result.isFailure)
            assertNull(rig.persisted(id))
        } finally {
            scope.cancel()
        }
    }
}
