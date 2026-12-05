package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * With the Telegram app on the forwarding whitelist, the bot's own forward arrived as a new
 * Telegram notification and was forwarded again, nested one level deeper each time.
 */
class ForwardEchoTest {

    @Test
    fun `our own forward coming back is recognised`() {
        assertTrue(isForwardEcho(title = "Axon Bot", text = "🔔 [WhatsApp] Mom\nCall me"))
        assertTrue(isForwardEcho(title = "Axon Bot", text = "  🔔 [Gmail] Invoice"))
    }

    @Test
    fun `an ordinary Telegram message is not`() {
        assertFalse(isForwardEcho(title = "Rashad", text = "see you at 8 🔔"))
        assertFalse(isForwardEcho(title = "Group", text = "[WhatsApp] is down"))
    }
}
