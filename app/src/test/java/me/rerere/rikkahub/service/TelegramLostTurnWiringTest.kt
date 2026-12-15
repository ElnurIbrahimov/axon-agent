package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.TelegramChatDao
import me.rerere.rikkahub.data.db.entity.TelegramChatEntity
import me.rerere.rikkahub.data.repository.TelegramChatRepository
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import me.rerere.rikkahub.data.telegram.TelegramLostTurns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The real [TelegramBotService.handleIncoming] around a turn: his accepted message is on record
 * while the turn runs (a kill there leaves it for the next start to own up to), and gone however
 * the turn ends - answered, failed or stopped - so no answered message is ever reported lost.
 * The turn itself is held at its first step (looking up the chat's conversation).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramLostTurnWiringTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val turnHeld = CompletableDeferred<Unit>()
    private val turnGoesOn = CompletableDeferred<Unit>()

    private inner class HeldChatDao : TelegramChatDao {
        override suspend fun getByChatId(chatId: Long): TelegramChatEntity? {
            turnHeld.complete(Unit)
            turnGoesOn.await()
            error("the rest of the turn is not part of this test")
        }
        override suspend fun getByConversationId(conversationId: String): TelegramChatEntity? = null
        override suspend fun chatIdsForConversation(conversationId: String): List<Long> = emptyList()
        override suspend fun upsert(row: TelegramChatEntity) = Unit
        override suspend fun deleteByChatId(chatId: Long) = Unit
        override suspend fun touch(chatId: Long, ms: Long) = Unit
        override suspend fun deleteForConversation(conversationId: String) = Unit
    }

    @Before
    fun setUp() {
        startKoin { modules(module { single { TelegramChatRepository(HeldChatDao()) } }) }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    private val cfg = TelegramBotConfig(token = "t", enabled = true, whitelist = setOf(42L))
    private val message = TelegramIncomingMessage(updateId = 900, messageId = 7, chatId = 42, senderId = 42, text = "what's on today?")

    private fun pending() = TelegramLostTurns(context).pending().map { it.chatId to it.messageId }

    @Test
    fun `the message is on record while its turn runs and cleared when the turn fails`() = runBlocking {
        val service = Robolectric.buildService(TelegramBotService::class.java).create().get()
        val turn = launch(start = CoroutineStart.UNDISPATCHED) { runCatching { service.handleIncoming(cfg, message) } }
        turnHeld.await()
        assertEquals("a kill now leaves it for the next start", listOf(42L to 7L), pending())

        turnGoesOn.complete(Unit)
        turn.join()
        assertTrue("the turn ended: nothing lost", pending().isEmpty())
    }

    @Test
    fun `a stopped turn is cleared too, even as its coroutine is cancelled`() = runBlocking {
        val service = Robolectric.buildService(TelegramBotService::class.java).create().get()
        val turn = launch(start = CoroutineStart.UNDISPATCHED) { service.handleIncoming(cfg, message) }
        turnHeld.await()
        assertEquals(listOf(42L to 7L), pending())

        // /stop, or the service going away, cancels the turn.
        turn.cancelAndJoin()
        assertTrue("no false lost-message notice at the next start", pending().isEmpty())
    }
}
