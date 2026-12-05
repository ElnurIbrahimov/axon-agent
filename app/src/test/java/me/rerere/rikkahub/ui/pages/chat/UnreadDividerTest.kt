package me.rerere.rikkahub.ui.pages.chat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** U6 - a chat opens on the first reply that came while it was away, with how many came. */
class UnreadDividerTest {

    private val zone = TimeZone.UTC

    private fun at(minute: Int) = LocalDateTime(2026, 11, 20, 10, minute)

    private fun node(role: MessageRole, minute: Int, finishedMinute: Int? = null) = MessageNode(
        messages = listOf(
            UIMessage(
                role = role,
                parts = listOf(UIMessagePart.Text("m$minute")),
                createdAt = at(minute),
                finishedAt = finishedMinute?.let(::at),
            ),
        ),
    )

    private fun ms(minute: Int) = at(minute).toInstant(zone).toEpochMilliseconds()

    @Test
    fun `the line sits above the first reply that finished after the last read`() {
        val nodes = listOf(
            node(MessageRole.USER, 0),
            node(MessageRole.ASSISTANT, 1, finishedMinute = 2),
            node(MessageRole.USER, 3),
            // Started before the chat was last read, finished after: it is new.
            node(MessageRole.ASSISTANT, 4, finishedMinute = 9),
            node(MessageRole.ASSISTANT, 10),
        )
        val mark = unreadMark(nodes, sinceMs = ms(5), zone = zone)!!
        assertEquals(nodes[3].id, mark.nodeId)
        assertEquals(2, mark.count)
    }

    @Test
    fun `nothing new, or never asked, draws no line`() {
        val nodes = listOf(node(MessageRole.USER, 0), node(MessageRole.ASSISTANT, 1, finishedMinute = 2))
        assertNull(unreadMark(nodes, sinceMs = ms(3), zone = zone))
        assertNull(unreadMark(nodes, sinceMs = null, zone = zone))
    }
}
