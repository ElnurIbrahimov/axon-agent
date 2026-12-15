package me.rerere.rikkahub.data.telegram

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The poll loop saves the update offset before it hands a message out, so a kill while his message
 * was downloading or being answered lost it with no reply and no trace. Now the accepted message is
 * on disk until its turn ends, and the next start of the bot owns up to it in that chat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramLostTurnsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val hour = 60L * 60 * 1000
    /** Each notice: the chat and the lost messages it names, oldest first. */
    private val sent = mutableListOf<Pair<Long, List<Long>>>()
    private var sendWorks = true

    private val send: suspend (Long, List<TelegramLostTurns.Pending>) -> Boolean = { chat, lost ->
        if (sendWorks) sent += chat to lost.map { it.messageId }
        sendWorks
    }

    @Before
    fun setUp() {
        TelegramLostTurns(context).pending().forEach { TelegramLostTurns(context).end(it.chatId, it.messageId) }
    }

    @Test
    fun `a message whose turn a kill cut off is owned up to at the next start, once`() = runBlocking {
        val killedRun = 1_800_000_000_000L
        // The killed run accepted the message; its turn never ended.
        TelegramLostTurns(context).begin(TelegramLostTurns.Pending(chatId = 42, messageId = 7, updateId = 900, atMs = killedRun))

        // The next start of the bot, a minute later: a fresh store reads it from disk.
        val restart = killedRun + 60_000L
        reportLostTurns(TelegramLostTurns(context), startedAtMs = restart, nowMs = restart, send = send)
        assertEquals("told in that chat, in reply to the lost message", listOf(42L to listOf(7L)), sent)

        reportLostTurns(TelegramLostTurns(context), startedAtMs = restart + 1, nowMs = restart + 1, send = send)
        assertEquals("only once", 1, sent.size)
    }

    @Test
    fun `several messages lost in one chat get one notice that names them all`() = runBlocking {
        val killedRun = 1_800_000_000_000L
        val store = TelegramLostTurns(context)
        // A turn running, a follow-up waiting behind it, and a piece held for the rest of its album.
        store.begin(TelegramLostTurns.Pending(chatId = 42, messageId = 12, updateId = 912, atMs = killedRun + 2))
        store.begin(TelegramLostTurns.Pending(chatId = 42, messageId = 10, updateId = 910, atMs = killedRun))
        store.begin(TelegramLostTurns.Pending(chatId = 42, messageId = 11, updateId = 911, atMs = killedRun + 1))
        store.begin(TelegramLostTurns.Pending(chatId = 77, messageId = 3, updateId = 913, atMs = killedRun + 3))

        val restart = killedRun + 60_000L
        reportLostTurns(TelegramLostTurns(context), startedAtMs = restart, nowMs = restart, send = send)

        assertEquals(listOf(42L to listOf(10L, 11L, 12L), 77L to listOf(3L)), sent.sortedBy { it.first })
        assertTrue(TelegramLostTurns(context).pending().isEmpty())
    }

    @Test
    fun `a turn that ended leaves nothing to report`() = runBlocking {
        val store = TelegramLostTurns(context)
        store.begin(TelegramLostTurns.Pending(chatId = 42, messageId = 8, updateId = 901, atMs = 1_000L))
        store.end(42, 8)
        reportLostTurns(TelegramLostTurns(context), startedAtMs = 2_000L, nowMs = 2_000L, send = send)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `this run's own turns are live, not lost`() = runBlocking {
        val start = 1_800_000_000_000L
        TelegramLostTurns(context).begin(TelegramLostTurns.Pending(chatId = 42, messageId = 9, updateId = 902, atMs = start + 5))
        reportLostTurns(TelegramLostTurns(context), startedAtMs = start, nowMs = start + 10, send = send)
        assertTrue(sent.isEmpty())
        assertEquals(1, TelegramLostTurns(context).pending().size)
    }

    @Test
    fun `a notice that could not be sent waits for the next start, a day-old loss is dropped`() = runBlocking {
        val start = 1_800_000_000_000L
        val store = TelegramLostTurns(context)
        store.begin(TelegramLostTurns.Pending(chatId = 1, messageId = 1, updateId = 1, atMs = start - hour))
        store.begin(TelegramLostTurns.Pending(chatId = 2, messageId = 2, updateId = 2, atMs = start - 30 * hour))

        sendWorks = false
        reportLostTurns(store, startedAtMs = start, nowMs = start, send = send)
        assertEquals("the fresh one stays", listOf(1L), store.pending().map { it.chatId })

        sendWorks = true
        reportLostTurns(store, startedAtMs = start + hour, nowMs = start + hour, send = send)
        assertEquals(listOf(1L to listOf(1L)), sent)
        assertTrue(store.pending().isEmpty())
    }
}
