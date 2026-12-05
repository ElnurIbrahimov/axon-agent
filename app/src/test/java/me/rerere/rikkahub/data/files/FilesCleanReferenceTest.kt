package me.rerere.rikkahub.data.files

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ChatBinEntity
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.repository.collectFileNames
import me.rerere.rikkahub.data.repository.referencedFileNames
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
 * Files → Clean used to delete every upload in the range, even the photos his chats, his
 * assistants and his teammates still show. It now keeps every file a chat (live or in
 * "Recently deleted"), a chat wallpaper or the settings name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FilesCleanReferenceTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun imagePart(url: String) = """[{"role":"user","parts":[{"type":"image","url":"$url"}]}]"""

    @Test
    fun `a file named in a message counts as in use`() = runBlocking {
        db.conversationDao().insert(
            ConversationEntity(
                id = "c1", assistantId = "a1", title = "Trip", nodes = "[]", createAt = 1L, updateAt = 2L,
                chatSuggestions = "[]", isPinned = false, wallpaper = "file:///data/user/0/app/files/upload/wall.jpg",
            ),
        )
        db.messageNodeDao().insertAll(
            listOf(
                MessageNodeEntity(
                    id = "n1", conversationId = "c1", nodeIndex = 0, selectIndex = 0,
                    messages = imagePart("file:///data/user/0/app/files/upload/photo.png"),
                ),
            ),
        )
        db.chatBinDao().insert(
            ChatBinEntity(
                conversationId = "gone", assistantId = "a1", assistantName = "Aura", title = "Old", messageCount = 1,
                conversationJson = """{"wallpaper":"file:///data/user/0/app/files/images/binned-wall.png"}""",
                fileUrls = "[]", deletedAt = 1L, reason = ChatBinReason.DELETED.wire,
            ),
        )
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO chat_bin_node (id, conversation_id, node_index, messages, select_index, branched) VALUES (?, ?, 0, ?, 0, 0)",
            arrayOf("b1", "gone", imagePart("file:///data/user/0/app/files/videos/clip.mp4")),
        )

        val names = referencedFileNames(db)

        assertEquals(setOf("photo.png", "wall.jpg", "binned-wall.png", "clip.mp4"), names)
    }

    @Test
    fun `a file named in the settings counts as in use`() {
        val settings = Settings(
            assistants = listOf(Assistant(avatar = Avatar.Image("file:///data/user/0/app/files/upload/face.png"))),
        )
        val names = HashSet<String>()

        collectFileNames(JsonInstant.encodeToString(settings), names)

        assertTrue(names.toString(), "face.png" in names)
    }

    @Test
    fun `a workspace file is ignored`() {
        val names = HashSet<String>()

        collectFileNames("""{"url":"file:///data/user/0/app/files/workspace/notes.md","q":"/files/upload/a.png?x=1"}""", names)

        assertEquals(setOf("a.png"), names)
    }
}
