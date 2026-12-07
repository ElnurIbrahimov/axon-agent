package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TelegramPollStallTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 409 Conflict on getUpdates (a webhook set on the bot, or another copy of the app or another
 * tool polling with the same token) used to switch the bot off for good, and he cannot switch it
 * back on from Telegram. Now the bot keeps trying every two minutes, tells him once, and takes
 * the update stream back by itself when the other poller stops.
 */
class TelegramPollConflictTest {

    @Test
    fun `a conflict never switches the bot off, a rejected token does`() {
        assertFalse(TelegramBotService.pollErrorEndsBot(409))
        assertTrue(TelegramBotService.pollErrorEndsBot(401))
        assertTrue(TelegramBotService.pollErrorEndsBot(404))
        assertFalse("flood control is waited out", TelegramBotService.pollErrorEndsBot(429))
        assertFalse("a server hiccup is retried", TelegramBotService.pollErrorEndsBot(502))
    }

    @Test
    fun `the retries settle at two minutes and stay under the stall threshold`() {
        val waits = (0..60).map { TelegramBotService.pollBackoffMs(it) }
        assertEquals(listOf(5_000L, 5_000L, 10_000L, 20_000L, 40_000L, 80_000L, 120_000L), waits.take(7))
        assertTrue("every two minutes from then on", waits.drop(6).all { it == 120_000L })
        assertTrue(
            "a wait between two 409s never reads as a dead loop",
            waits.all { it < TelegramPollStallTracker.DEFAULT_STALL_THRESHOLD_MS },
        )
    }

    @Test
    fun `one notice goes up at the fifth conflict in a row, not before and not again`() {
        assertEquals(5, TelegramBotService.CONFLICT_NOTICE_AFTER)
        val posts = (1..50).filter { TelegramBotService.postsConflictNotice(it) }
        assertEquals(listOf(5), posts)
    }

    @Test
    fun `a real answer takes the notice down only when it went up`() {
        assertFalse(TelegramBotService.clearsConflictNotice(0))
        assertFalse(TelegramBotService.clearsConflictNotice(4))
        assertTrue(TelegramBotService.clearsConflictNotice(5))
        assertTrue(TelegramBotService.clearsConflictNotice(40))
    }

    @Test
    fun `a new run of conflicts after the stream came back tells him again`() {
        var inARow = 0
        val notices = mutableListOf<String>()
        fun conflict() {
            inARow++
            if (TelegramBotService.postsConflictNotice(inARow)) notices += "up"
        }
        fun answer() {
            if (TelegramBotService.clearsConflictNotice(inARow)) notices += "down"
            inARow = 0
        }
        repeat(7) { conflict() }
        answer()
        answer()
        repeat(3) { conflict() }
        answer()
        repeat(5) { conflict() }
        assertEquals(listOf("up", "down", "up"), notices)
    }
}
