package me.rerere.locallm.litert

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app keeps helper calls (titles, summaries) off an on-device model while it serves a chat:
 * a helper's prompt would replace the chat's turns in the KV cache, so the next chat turn read
 * the whole chat again, or it landed between the chat's engine load and its turn. These are the
 * states [LiteRtRuntime.holdsChat] reports.
 */
class ChatHoldTest {

    @Test
    fun `an idle runtime holds no chat`() {
        assertFalse(ChatHold().holds())
    }

    @Test
    fun `a chat holds the runtime from its start, before the engine has loaded`() {
        val hold = ChatHold()
        hold.chatStarted()
        assertTrue(hold.holds())
    }

    @Test
    fun `a finished chat turn holds on while its turns stay in the KV cache`() {
        val hold = ChatHold()
        hold.chatStarted()
        hold.turnKept(chat = true)
        hold.chatEnded()
        assertTrue("the next chat turn would reuse those turns", hold.holds())
    }

    @Test
    fun `a chat stopped or failed mid-turn lets go when it ends`() {
        val hold = ChatHold()
        hold.turnKept(chat = true)
        hold.chatStarted()
        hold.turnsLost()
        assertTrue("still running", hold.holds())
        hold.chatEnded()
        assertFalse(hold.holds())
    }

    @Test
    fun `a helper's turn holds nothing and replaces the chat's turns`() {
        val hold = ChatHold()
        hold.turnKept(chat = true)
        hold.turnKept(chat = false)
        assertFalse(hold.holds())
    }

    @Test
    fun `a rebuilt conversation or a closed engine lets go`() {
        val hold = ChatHold()
        hold.turnKept(chat = true)
        hold.turnsLost()
        assertFalse(hold.holds())
    }

    @Test
    fun `overlapping chats hold until the last one ends`() {
        val hold = ChatHold()
        hold.chatStarted()
        hold.chatStarted()
        hold.chatEnded()
        assertTrue(hold.holds())
        hold.chatEnded()
        assertFalse(hold.holds())
    }
}
