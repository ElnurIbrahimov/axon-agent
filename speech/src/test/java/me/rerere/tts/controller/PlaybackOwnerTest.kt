package me.rerere.tts.controller

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackOwnerTest {

    private val chat = Any()
    private val assistPanel = Any()

    @Test
    fun `closing the assist panel leaves the chat's speech playing`() {
        val owner = PlaybackOwner()
        owner.claim(chat)

        assertFalse(owner.ownedBy(assistPanel))
        assertTrue(owner.ownedBy(chat))
    }

    @Test
    fun `speech started by the app itself belongs to no screen`() {
        val owner = PlaybackOwner()
        owner.claim(null)

        assertFalse(owner.ownedBy(chat))
        owner.claim(chat)
        owner.release()
        assertFalse(owner.ownedBy(chat))
    }
}
