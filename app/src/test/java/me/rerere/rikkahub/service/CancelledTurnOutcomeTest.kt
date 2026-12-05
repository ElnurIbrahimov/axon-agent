package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
import me.rerere.rikkahub.data.ai.isCancelledTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.5.1/P0.5.2 - a user-stopped turn is a terminal, non-success
 * outcome. GenerationLoop stamps [STOP_REASON_CANCELLED]; the cron runner must classify
 * that marker as `cancelled` (so no success notification is posted for interrupted work),
 * while other forced stops keep the historic "success + stopped early" note.
 */
class CancelledTurnOutcomeTest {

    @Test
    fun `cancelled marker is a stable contract`() {
        assertEquals("cancelled", STOP_REASON_CANCELLED)
        assertTrue(isCancelledTurn(STOP_REASON_CANCELLED))
        assertFalse(isCancelledTurn(null))
        assertFalse(isCancelledTurn("turn_budget"))
    }

    @Test
    fun `cron classifies a cancelled turn as cancelled, not success`() {
        val outcome = requireNotNull(classifyStoppedLlmRun(completed = true, stopNote = STOP_REASON_CANCELLED))
        assertEquals("cancelled", outcome.status)
        assertTrue(outcome.note.contains(STOP_REASON_CANCELLED))
    }

    @Test
    fun `cron keeps success for non-cancel forced stops`() {
        val outcome = requireNotNull(classifyStoppedLlmRun(completed = true, stopNote = "turn_budget"))
        assertEquals("success", outcome.status)
        assertTrue(outcome.note.contains("stopped early"))
        assertTrue(outcome.note.contains("turn_budget"))
    }

    @Test
    fun `natural completion and timeout keep the existing paths`() {
        assertNull(classifyStoppedLlmRun(completed = true, stopNote = null))
        assertNull(
            "timeouts are classified by finishRunLlm, not the stop marker",
            classifyStoppedLlmRun(completed = false, stopNote = STOP_REASON_CANCELLED),
        )
    }
}
