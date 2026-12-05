package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.telegram.TelegramIncomingMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Wave 6: the name a Telegram message keeps in its conversation. Someone else's lines keep theirs;
 * his own lines keep none, in a group bridged to a room as well as in his own chat, so the room
 * shows them as his and not as "Sam (Telegram)".
 */
class TelegramSenderNameTest {

    private val owner = 7L

    private fun message(chatId: Long, senderId: Long?, name: String?) =
        TelegramIncomingMessage(updateId = 1, messageId = 1, chatId = chatId, senderId = senderId, text = "hi", senderName = name)

    @Test
    fun hisOwnLinesKeepNoSenderName() {
        assertNull("his own chat", telegramSenderNameFor(message(owner, owner, "Sam"), owner))
        assertNull("a group he writes in", telegramSenderNameFor(message(-100_555L, owner, "Sam"), owner))
        assertEquals("Ilqar", telegramSenderNameFor(message(-100_555L, 42L, "Ilqar"), owner))
        assertEquals("someone", telegramSenderNameFor(message(-100_555L, 42L, null), owner))
        assertEquals("with no owner chat set, nobody counts as him", "Sam", telegramSenderNameFor(message(-100_555L, owner, "Sam"), null))
    }
}
