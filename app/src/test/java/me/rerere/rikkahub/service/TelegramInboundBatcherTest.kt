package me.rerere.rikkahub.service

import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The batcher on its own (B9, Telegram minors from the B2 and B4 reviews): its size cap holds when a
 * backlog after a network gap offers many pieces at once. And the queue of follow-ups waiting their
 * turn ([PendingTurns]): a /stop drops only what came before it, and no empty per-chat set stays behind.
 */
class TelegramInboundBatcherTest {

    private val cfg = TelegramBotConfig(whitelist = setOf(7L))

    private fun piece(updateId: Long) =
        TelegramIncomingMessage(updateId = updateId, messageId = updateId, chatId = 7, senderId = 7, text = "part $updateId")

    @Test
    fun `a backlog bigger than a batch goes out in batches no bigger than the cap`() = runTest {
        val sent = mutableListOf<List<Long>>()
        val batcher = TelegramInboundBatcher(this, quietMs = 100, maxWaitMs = 1_000, maxItems = 5) { _, _, pieces ->
            sent += pieces.map { it.updateId }
        }

        // One getUpdates batch: every piece is offered before any timer runs.
        (1L..12L).forEach { batcher.offer(cfg, piece(it)) }
        advanceUntilIdle()

        assertEquals(listOf(5, 5, 2), sent.map { it.size })
        assertEquals("in order, none lost or twice", (1L..12L).toList(), sent.flatten())
    }

    @Test
    fun `a stop drops only what came before it, and a chat with nothing on its way leaves no entry`() {
        val turns = PendingTurns()
        val before = kotlinx.coroutines.Job()
        val after = kotlinx.coroutines.Job()
        val elsewhere = kotlinx.coroutines.Job()
        turns.mark(7, before, updateId = 10)
        turns.mark(7, after, updateId = 12)
        turns.mark(9, elsewhere, updateId = 11)

        assertEquals("the /stop is update 11", listOf(before), turns.takeBefore(7, beforeUpdateId = 11))
        assertEquals(setOf(7L, 9L), turns.chats())

        turns.unmark(7, after)
        assertEquals(setOf(9L), turns.chats())
        assertEquals(listOf(elsewhere), turns.takeBefore(9, beforeUpdateId = 12))
        assertEquals("no empty set left for either chat", emptySet<Long>(), turns.chats())
    }

    @Test
    fun `a follow-up leaving the line learns whether a stop took it first`() {
        // It becomes the running turn before it leaves the line: false means a /stop or /new took it
        // off (and cancelled it), so it is told instead of running, or dying without a word.
        val turns = PendingTurns()
        val taken = kotlinx.coroutines.Job()
        val kept = kotlinx.coroutines.Job()
        turns.mark(7, taken, updateId = 10)
        turns.mark(7, kept, updateId = 12)
        turns.takeBefore(7, beforeUpdateId = 11)

        assertFalse("a stop took it", turns.unmark(7, taken))
        assertTrue("still in the line", turns.unmark(7, kept))
        assertFalse("already gone", turns.unmark(7, kept))
        assertFalse(turns.unmark(7, null))
    }
}
