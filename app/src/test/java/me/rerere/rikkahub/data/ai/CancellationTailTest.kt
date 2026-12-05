package me.rerere.rikkahub.data.ai

import kotlin.time.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L01-1 - a cancelled turn must be finalized on an ASSISTANT message.
 *
 * The bug: the cancellation finalize wrote `finishedAt` + `stopReason` onto `messages.last()`
 * whatever its role was. Stopping before the first token therefore stamped the user's own
 * message (the chat bubble renders a "stopped" label for whatever message carries the
 * reason) and produced no assistant marker, so cron / sub-agent consumers of
 * `isCancelledTurn` could not tell the turn apart from a normal one.
 */
class CancellationTailTest {

    private val now = Clock.System.now().toLocalDateTime(TimeZone.UTC)

    private fun user(text: String = "hi") = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
    )

    private fun assistant(text: String = "hello") = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
    )

    @Test
    fun `stop before the first token adds an assistant tail and leaves the user message alone`() {
        val userMessage = user()
        val result = finalizeCancelledMessages(listOf(userMessage), now)

        assertEquals(2, result.size)
        assertEquals(MessageRole.USER, result[0].role)
        assertNull("the user message must not carry a stop reason", result[0].stopReason)
        assertNull("the user message must not be marked finished", result[0].finishedAt)

        assertEquals(MessageRole.ASSISTANT, result[1].role)
        assertEquals(STOP_REASON_CANCELLED, result[1].stopReason)
        assertEquals(now, result[1].finishedAt)
        assertTrue(result[1].parts.isEmpty())
    }

    @Test
    fun `an existing assistant tail is finalized in place`() {
        val reply = assistant()
        val result = finalizeCancelledMessages(listOf(user(), reply), now)

        assertEquals(2, result.size)
        assertEquals(reply.id, result[1].id)
        assertEquals(STOP_REASON_CANCELLED, result[1].stopReason)
        assertEquals(now, result[1].finishedAt)
    }

    @Test
    fun `an already stamped forced-stop reason is preserved`() {
        val reply = assistant().copy(stopReason = "turn_budget")
        val result = finalizeCancelledMessages(listOf(user(), reply), now)

        assertEquals("turn_budget", result[1].stopReason)
        assertEquals(now, result[1].finishedAt)
    }

    @Test
    fun `an empty conversation stays empty`() {
        assertTrue(finalizeCancelledMessages(emptyList(), now).isEmpty())
    }
}
