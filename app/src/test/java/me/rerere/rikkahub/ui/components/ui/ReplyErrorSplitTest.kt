package me.rerere.rikkahub.ui.components.ui

import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatErrorOrigin
import org.junit.Assert.assertEquals
import org.junit.Test

/** U8b - a failed reply's card goes in the chat; an action's or a warning's keeps floating. */
class ReplyErrorSplitTest {

    @Test
    fun `reply failures go inline, the rest float`() {
        val reply = ChatError(error = RuntimeException("503"), origin = ChatErrorOrigin.REPLY)
        val action = ChatError(error = RuntimeException("copy failed"), origin = ChatErrorOrigin.ACTION)
        val warning = ChatError(error = RuntimeException("slow"), origin = ChatErrorOrigin.WARNING)
        val (inline, floating) = splitReplyErrors(listOf(action, reply, warning))
        assertEquals(listOf(reply), inline)
        assertEquals(listOf(action, warning), floating)
    }
}
