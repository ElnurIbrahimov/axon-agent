package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.FolderEntity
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
 * The start-up step for chats an earlier merge put into folders that do not exist: they were in no
 * list. It runs at every start, so it must leave every other chat exactly as it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnfileMissingFoldersTest {

    private lateinit var db: AppDatabase
    private val dao get() = db.conversationDao()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private suspend fun chat(id: String, assistant: String, folder: String) {
        dao.insert(
            ConversationEntity(
                id = id, assistantId = assistant, title = id, nodes = "[]", createAt = 1L, updateAt = 2L,
                chatSuggestions = "[]", isPinned = false, folderId = folder,
            ),
        )
    }

    private suspend fun folders() = dao.getAllIds().sorted().associateWith { dao.getConversationById(it)!!.folderId }

    @Test
    fun `only chats of folders that do not exist are taken out, and a second start changes nothing`() = runBlocking {
        db.folderDao().insert(FolderEntity(id = "travel", assistantId = "sam", name = "Travel", createAt = 1L))
        chat("filed", assistant = "sam", folder = "travel")
        chat("hidden", assistant = "sam", folder = "gone")
        chat("plain", assistant = "sam", folder = "")
        chat("missing-assistant", assistant = "nobody", folder = "travel")
        val before = dao.getConversationById("hidden")!!

        assertEquals(1, dao.unfileFromMissingFolders())

        val after = mapOf("filed" to "travel", "hidden" to "", "missing-assistant" to "travel", "plain" to "")
        assertEquals(after, folders())
        assertEquals("nothing else about it changes", before.copy(folderId = ""), dao.getConversationById("hidden"))
        assertEquals("nobody", dao.getConversationById("missing-assistant")!!.assistantId)
        assertEquals(0, dao.unfileFromMissingFolders())
        assertEquals(after, folders())
    }

    @Test
    fun `a folder table that cannot be read moves nothing`() = runBlocking {
        db.folderDao().insert(FolderEntity(id = "travel", assistantId = "sam", name = "Travel", createAt = 1L))
        chat("filed", assistant = "sam", folder = "travel")
        db.openHelper.writableDatabase.execSQL("DROP TABLE conversation_folder")

        assertTrue(runCatching { dao.unfileFromMissingFolders() }.isFailure)
        assertEquals(mapOf("filed" to "travel"), folders())
    }
}
