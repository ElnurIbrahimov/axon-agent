package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The drawer's light rows say which chats are incognito, so its menu and delete wording can. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DrawerIncognitoRowTest {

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

    private fun row(id: String, title: String, incognito: Boolean) = ConversationEntity(
        id = id,
        assistantId = "assistant",
        title = title,
        nodes = "[]",
        createAt = 1L,
        updateAt = 1L,
        chatSuggestions = "[]",
        isPinned = false,
        isEphemeral = incognito,
    )

    @Test
    fun `a light row carries the incognito flag`() = runBlocking {
        val dao = db.conversationDao()
        dao.insert(row("secret", "Trip secret", incognito = true))
        dao.insert(row("plain", "Trip plain", incognito = false))
        val rows = dao.searchConversationsByTitle("Trip", null).associate { it.id to it.isEphemeral }
        assertEquals(mapOf("secret" to true, "plain" to false), rows)
    }
}
