package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TelegramBotConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Group E fix round 5, N14: his apps' notifications go only to his own private chat with the bot
 * (TelegramBotConfig.ownerChatId), never to a Default chat that is a group or someone else.
 */
class NotificationForwardChatTest {

    @Test
    fun aGroupAsDefaultChatNeverGetsHisNotifications() {
        assertEquals(7L, notificationForwardChatId(TelegramBotConfig(defaultChatId = -100_555L, whitelist = setOf(7L))))
    }

    @Test
    fun noOwnerChatMeansNoForward() {
        assertNull(notificationForwardChatId(TelegramBotConfig(defaultChatId = null, whitelist = setOf(7L, 42L))))
        assertEquals(7L, notificationForwardChatId(TelegramBotConfig(defaultChatId = 7L, whitelist = setOf(7L, 42L))))
    }

    /** Group E carry-over, N28: the settings page and the status tool say where forwards really go. */
    @Test
    fun theSettingsAndStatusDescribeWhereForwardsReallyGo() {
        // A group as Default chat with two people whitelisted: nothing is forwarded.
        assertNull(notificationForwardTarget(TelegramBotConfig(enabled = true, defaultChatId = -100_555L, whitelist = setOf(7L, 42L))))
        // No Default chat and only he is whitelisted: forwards go to his chat.
        assertEquals(7L, notificationForwardTarget(TelegramBotConfig(enabled = true, defaultChatId = null, whitelist = setOf(7L))))
        assertEquals(7L, notificationForwardTarget(TelegramBotConfig(enabled = true, defaultChatId = 7L, whitelist = setOf(7L, 42L))))
        // The bot off: nothing.
        assertNull(notificationForwardTarget(TelegramBotConfig(enabled = false, defaultChatId = 7L, whitelist = setOf(7L))))
        assertNull(notificationForwardTarget(null))
    }
}
