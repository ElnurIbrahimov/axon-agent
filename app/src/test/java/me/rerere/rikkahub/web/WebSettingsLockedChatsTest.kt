package me.rerere.rikkahub.web

import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertFalse
import org.junit.Test

/** Which chats are locked is private: the web settings feed must not point a client at them. */
class WebSettingsLockedChatsTest {

    @Test
    fun `the web settings payload never names the locked chats`() {
        val id = "0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0"
        val payload = redactSettingsForWeb(Settings(lockedChatIds = listOf(id)))
        assertFalse(payload, payload.contains(id))
    }
}
