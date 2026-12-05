package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.service.chat.WaitingOnOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** U7 - a new chat leads with what waits, then what is due, then what runs; three at most. */
class StartRowsTest {

    private fun waiting(id: Uuid) = WaitingOnOwner(
        conversationId = id,
        title = "t",
        tool = UIMessagePart.Tool(toolCallId = "c", toolName = "tap", input = "{}", approvalState = ToolApprovalState.Pending),
        count = 1,
        isQuestion = false,
        question = null,
        updatedAtMs = 0L,
    )

    private fun due(text: String) = CommitmentEntity(
        id = text,
        text = text,
        status = "open",
        dueAt = 1L,
        createdAt = 0L,
        updatedAt = 0L,
    )

    @Test
    fun `most pressing first, three at most`() {
        val other = Uuid.random()
        val rows = startRows(
            waiting = listOf(waiting(other) to "Waiting on you: Tap"),
            due = listOf(due("Due: Call the bank"), due("Due: Pay rent")),
            running = listOf("Running: Morning research" to null),
            currentConversationId = Uuid.random(),
        )
        assertEquals(
            listOf(StartRow.Kind.WAITING, StartRow.Kind.DUE, StartRow.Kind.DUE),
            rows.map { it.kind },
        )
        assertEquals(Screen.Chat(other.toString()), rows[0].target)
    }

    @Test
    fun `the open chat is not shown as waiting elsewhere, and nothing live means no rows`() {
        val here = Uuid.random()
        assertTrue(startRows(listOf(waiting(here) to "w"), emptyList(), emptyList(), here).isEmpty())
        assertTrue(startRows(emptyList(), emptyList(), emptyList(), null).isEmpty())
    }
}
