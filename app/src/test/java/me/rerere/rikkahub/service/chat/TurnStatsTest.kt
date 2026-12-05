package me.rerere.rikkahub.service.chat

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.StepUsage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** W0.4 - the phone course reads one line per reply: its numbers, never its words. */
class TurnStatsTest {

    private fun call(name: String, state: ToolApprovalState, done: Boolean = true) = UIMessagePart.Tool(
        toolCallId = name,
        toolName = name,
        input = "{}",
        output = if (done) listOf(UIMessagePart.Text("{}")) else emptyList(),
        approvalState = state,
    )

    @Test
    fun `a finished turn reads its steps, tokens, time and approvals`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                call("launch_app", ToolApprovalState.Approved),
                call("tap", ToolApprovalState.Approved),
                call("tap", ToolApprovalState.Denied("no", DenialSource.USER)),
                call("read_window_tree", ToolApprovalState.Auto),
                UIMessagePart.Text("Done, Wi-Fi is off."),
            ),
            createdAt = LocalDateTime(2026, 11, 21, 9, 0, 0),
            finishedAt = LocalDateTime(2026, 11, 21, 9, 0, 48),
            usage = TokenUsage(promptTokens = 41230, completionTokens = 812, cachedTokens = 30112),
            stepUsages = List(6) { StepUsage(prompt = 1, cached = 0, completion = 1) },
        )
        val id = Uuid.parse("1a2b3c4d-0000-0000-0000-000000000000")
        assertEquals(
            "conv=1a2b3c4d steps=6 in=41230 cached=30112 out=812 secs=48 asked=3 pending=0 stop=done " +
                "tools=launch_app,tap,read_window_tree",
            turnStatsLine(id, message, zone = TimeZone.UTC),
        )
    }

    @Test
    fun `a turn parked on an approval says so`() {
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(call("tap", ToolApprovalState.Pending, done = false)),
            createdAt = LocalDateTime(2026, 11, 21, 9, 0, 0),
        )
        val line = turnStatsLine(Uuid.random(), message, nowMs = 0L, zone = TimeZone.UTC)
        assertEquals(true, line.contains(" asked=1 pending=1 "))
    }
}
