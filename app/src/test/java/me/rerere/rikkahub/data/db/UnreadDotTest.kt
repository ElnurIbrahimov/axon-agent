package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.ConversationReadMarks
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.keepingReadMarks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The sidebar's unread dot: a reply nobody saw marks the chat until it is opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UnreadDotTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(id: String, title: String = "chat") = ConversationEntity(
        id = id,
        assistantId = "assistant",
        title = title,
        nodes = "[]",
        createAt = 1L,
        updateAt = 1L,
        chatSuggestions = "[]",
        isPinned = false,
    )

    private fun unread(id: String): Boolean = runBlocking {
        db.conversationDao().readMarks(id)!!.let { it.replyDoneAt > it.lastReadAt }
    }

    @Test
    fun `a reply nobody saw leaves the chat unread until it is opened`() = runBlocking {
        val dao = db.conversationDao()
        dao.insert(row("c"))
        assertFalse(unread("c"))
        dao.markReplyDone("c", at = 100L, read = false)
        assertTrue(unread("c"))
        // A clock behind the reply's time still clears the dot.
        dao.markRead("c", at = 50L)
        assertFalse(unread("c"))
    }

    @Test
    fun `a reply that finishes while the chat is on screen is read at once`() = runBlocking {
        val dao = db.conversationDao()
        dao.insert(row("c"))
        dao.markReplyDone("c", at = 100L, read = true)
        assertFalse(unread("c"))
    }

    @Test
    fun `the sidebar rows carry the unread marks`() = runBlocking {
        val dao = db.conversationDao()
        dao.insert(row("c", title = "Trip plan"))
        dao.markReplyDone("c", at = 100L, read = false)
        val light = dao.searchConversationsByTitle("Trip", null).single()
        assertEquals(100L, light.replyDoneAt)
        assertEquals(0L, light.lastReadAt)
    }

    @Test
    fun `saving the chat keeps its unread marks`() = runBlocking {
        val dao = db.conversationDao()
        dao.insert(row("c"))
        dao.markReplyDone("c", at = 100L, read = false)
        // The save path writes the whole row; the marks it does not own are carried over.
        dao.update(row("c", title = "renamed").keepingReadMarks(dao.readMarks("c")))
        assertTrue(unread("c"))
        assertEquals(ConversationReadMarks(100L, 0L), dao.readMarks("c"))
    }
}
