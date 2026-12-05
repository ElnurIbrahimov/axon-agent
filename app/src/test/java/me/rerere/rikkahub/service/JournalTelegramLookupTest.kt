package me.rerere.rikkahub.service

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.model.Conversation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Group X carry-over 4 (C4): the journal's database lookup, not only its rule. A room bound to his
 * chat (7) and someone else's (42) is left out over the real DAO; reading only the first binding
 * (getByConversationId, LIMIT 1, which returns his chat) would journal it again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JournalTelegramLookupTest {

    private lateinit var db: AppDatabase
    private val owner = 7L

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

    private fun chat(title: String) = Conversation(assistantId = kotlin.uuid.Uuid.random(), title = title, messageNodes = emptyList())

    private suspend fun bind(chatId: Long, conversation: Conversation) =
        db.telegramChatDao().upsert(TelegramChatEntity(chatId = chatId, conversationId = conversation.id.toString(), createdAtMs = 0, lastMessageAtMs = 0))

    @Test
    fun aRoomBoundToHisChatAndChat42IsLeftOutOverTheRealDao() = runBlocking {
        val room = chat("Trip room")
        val plain = chat("Shopping")
        bind(owner, room)
        bind(42L, room)
        assertEquals(listOf(room.id.toString()), othersTelegramConversations(listOf(room, plain), db.telegramChatDao(), owner))
    }

    @Test
    fun hisOwnChatAloneIsJournaled() = runBlocking {
        val his = chat("[Telegram 7]")
        bind(owner, his)
        assertEquals(emptyList<String>(), othersTelegramConversations(listOf(his), db.telegramChatDao(), owner))
    }
}
