package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.message.stopReasonLabelRes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol follow-up (L2-F3): pins the loop stop-marker contract - which exits
 * stamp which marker, and that the marker maps to a localized label.
 */
class GenerationLoopStopReasonTest {

    @Test
    fun budgetForceEnd_mapsToTurnBudget() {
        assertEquals("turn_budget", resolveStopReason("turn_budget", false))
    }

    @Test
    fun tokenBudgetForceEnd_mapsToTokenBudget() {
        // Ten-lens 2026-10-11 L10-01 - the loop's hard-cap auto-stop stamps its own marker.
        assertEquals("token_budget", resolveStopReason("token_budget", false))
    }

    @Test
    fun guardForceEnd_mapsToLoopGuard() {
        assertEquals("loop_guard", resolveStopReason("loop_guard", false))
    }

    @Test
    fun stepExhaustion_mapsToMaxSteps() {
        assertEquals("max_steps", resolveStopReason(null, false))
    }

    @Test
    fun naturalExit_mapsToNull() {
        assertNull(resolveStopReason(null, true))
    }

    @Test
    fun forcedStop_winsOverNaturalFlag() {
        assertEquals("turn_budget", resolveStopReason("turn_budget", true))
    }

    @Test
    fun forcedStop_beforeAnyAssistantMessage_needsSyntheticTail() {
        // ten-lens 2026-10-12 (R2 P2-1) - a hard cap hit at step 0 used to end the turn
        // invisibly (no message, no marker, success path). The stamp site must synthesize
        // an assistant tail carrying the stop reason in exactly this case.
        assertTrue(needsSyntheticStopTail("token_budget", listOf(userMessage())))
        assertTrue(needsSyntheticStopTail("turn_budget", listOf(userMessage())))
        assertTrue(needsSyntheticStopTail("loop_guard", emptyList()))
    }

    @Test
    fun forcedStop_withAnAssistantMessage_doesNotSynthesize() {
        assertFalse(needsSyntheticStopTail("token_budget", listOf(userMessage(), assistantMessage())))
    }

    @Test
    fun forcedStop_afterEarlierReplies_stillSynthesizes() {
        // The token cap only trips once earlier replies spent tokens, so the chat always has an
        // assistant message somewhere; the stop at step 0 of the NEW turn must still be visible.
        assertTrue(
            needsSyntheticStopTail(
                "token_budget",
                listOf(userMessage(), assistantMessage(), userMessage()),
            ),
        )
    }

    @Test
    fun naturalStop_neverSynthesizes() {
        assertFalse(needsSyntheticStopTail(null, listOf(userMessage())))
    }

    private fun userMessage() = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))

    private fun assistantMessage() = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())

    @Test
    fun label_mapsKnownReasons_andFallsBackToGeneric() {
        assertEquals(R.string.chat_stop_reason_turn_budget, stopReasonLabelRes("turn_budget"))
        assertEquals(R.string.chat_stop_reason_token_budget, stopReasonLabelRes("token_budget"))
        assertEquals(R.string.chat_stop_reason_loop_guard, stopReasonLabelRes("loop_guard"))
        assertEquals(R.string.chat_stop_reason_max_steps, stopReasonLabelRes("max_steps"))
        assertEquals(R.string.chat_stop_reason_tool_errors, stopReasonLabelRes("tool_errors"))
        assertEquals(R.string.chat_stop_reason_generic, stopReasonLabelRes("future_reason"))
    }

    @Test
    fun label_timeLimitOnAModelOnThePhone_saysWhatHelpsThere() {
        assertEquals(R.string.chat_stop_reason_turn_budget_local, stopReasonLabelRes("turn_budget", onDevice = true))
        assertEquals(R.string.chat_stop_reason_turn_budget, stopReasonLabelRes("turn_budget", onDevice = false))
        // Only the time limit reads differently there.
        assertEquals(R.string.chat_stop_reason_max_steps, stopReasonLabelRes("max_steps", onDevice = true))
        assertEquals(R.string.chat_stop_reason_truncated, stopReasonLabelRes("truncated", onDevice = true))
    }

    @Test
    fun toolErrorsStopReason_requiresNoFinalAnswer() {
        // deep-10 C05 - a recovered turn ("tool failed, here is the answer") is finished.
        assertEquals("tool_errors", toolErrorsStopReason(true, 2, 2, null))
        assertEquals("tool_errors", toolErrorsStopReason(true, 2, 2, "   "))
        assertNull(toolErrorsStopReason(true, 2, 2, "I couldn't read the page, but here's the summary."))
        assertNull(toolErrorsStopReason(true, 2, 1, null))
        assertNull(toolErrorsStopReason(false, 2, 2, null))
        assertNull(toolErrorsStopReason(true, 0, 0, null))
    }

    @Test
    fun loopEnforcesTheHardTokenCap() {
        // Ten-lens 2026-10-11 L10-01 - source pin: the step loop checks the live message
        // list against the assistant's hard cap and force-ends with the token_budget marker.
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        // The baseline adds usage of messages outside the sent window (compaction), and the
        // turn's own usage so far (the reply holds only the current step's).
        assertTrue(src.contains("TokenBudgetTracker.aggregateTurn(messages, budgetBaseline, turnUsage)"))
        assertTrue(src.contains("forcedStop = \"token_budget\""))
        assertTrue(src.contains("assistant.tokenBudgetHardCap != null"))
    }
}
