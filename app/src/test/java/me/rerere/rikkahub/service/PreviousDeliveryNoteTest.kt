package me.rerere.rikkahub.service

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A scheduled run is reminded of its last delivery so a daily brief stops repeating itself. */
class PreviousDeliveryNoteTest {

    private val utc = ZoneId.of("UTC")
    private val at = ZonedDateTime.of(2026, 11, 4, 8, 0, 0, 0, utc).toInstant().toEpochMilli()

    @Test
    fun `the note quotes the last reply with its date and drops citation markers`() {
        val note = previousDeliveryNote("Rates held [citation,reuters.com](a1b2). Oil rose.", at, utc)!!
        assertTrue(note.contains("Wed 4 Nov, 08:00"))
        assertTrue(note.contains("Rates held. Oil rose."))
        assertFalse(note.contains("citation"))
        assertTrue(note.contains("do not repeat items already reported"))
    }

    @Test
    fun `a long reply is capped and an empty one gives no note`() {
        val note = previousDeliveryNote("word ".repeat(1_000), at, utc)!!
        assertTrue(note.length < 1_800)
        assertTrue(note.contains(" …"))
        assertNull(previousDeliveryNote("   ", at, utc))
    }

    @Test
    fun `the note never shows in the scheduled chat`() {
        val note = previousDeliveryNote("Yesterday's items", at, utc)!!
        val conv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(UIMessagePart.Text(CRON_DELIVERY_DIRECTIVE + "\n\n" + note + "\n\nSummarize the news")),
                    ),
                ),
            ),
        )
        val text = (stripCronDirectiveFromConversation(conv).messageNodes.first().currentMessage.parts.first() as UIMessagePart.Text).text
        assertEquals("Summarize the news", text)
    }
}
