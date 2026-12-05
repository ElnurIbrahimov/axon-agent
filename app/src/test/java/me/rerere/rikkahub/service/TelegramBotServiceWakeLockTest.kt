package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The long-poll loop held a partial wake lock through every 30 s wait while the screen was
 * off, back to back, so the phone never deep-slept with the bot on. The wait now holds no
 * lock: after each reply a short lock covers sending the next poll (so the phone never sleeps
 * with nothing outstanding), and a longer one covers handing off updates that arrived.
 */
class TelegramBotServiceWakeLockTest {

    @Test
    fun `an empty poll with the screen off keeps the CPU up just long enough to poll again`() {
        assertEquals(TelegramBotService.NEXT_POLL_WAKELOCK_MS, TelegramBotService.pollWakeLockMs(isInteractive = false, updateCount = 0))
        assertEquals(TelegramBotService.NEXT_POLL_WAKELOCK_MS, TelegramBotService.pollWakeLockMs(isInteractive = null, updateCount = 0))
    }

    @Test
    fun `updates that arrive with the screen off are handed off under the longer lock`() {
        assertEquals(TelegramBotService.DISPATCH_WAKELOCK_MS, TelegramBotService.pollWakeLockMs(isInteractive = false, updateCount = 2))
    }

    @Test
    fun `screen on needs no lock at all`() {
        assertEquals(0L, TelegramBotService.pollWakeLockMs(isInteractive = true, updateCount = 5))
    }
}
