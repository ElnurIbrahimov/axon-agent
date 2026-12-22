package me.rerere.rikkahub.service

import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2 (W m7): a new Telegram message while a let-through tool still runs is taken as "drop the
 * stuck turn" and cancels it. A running record_audio is left alone: the message is bounced instead,
 * so the recording and its file are not lost.
 */
class TelegramInFlightToolTest {

    private fun running(tool: String, state: ToolApprovalState = ToolApprovalState.Approved) = listOf(
        UIMessage.user("go"),
        UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = tool, input = "{}", approvalState = state)),
        ),
    )

    @Test
    fun aRunningRecordingIsNotAStuckTurn() {
        assertFalse(inFlightApprovedTool(running("record_audio")))
        assertTrue(inFlightApprovedTool(running("termux_run_command")))
    }

    /** A second message right after a typed answer used to cancel the turn that was about to go on with it. */
    @Test
    fun aQuestionJustAnsweredIsNotAStuckTurn() {
        assertFalse(inFlightApprovedTool(running("ask_user", ToolApprovalState.Answered("""{"answers":{"q0":"blue"}}"""))))
    }
}
