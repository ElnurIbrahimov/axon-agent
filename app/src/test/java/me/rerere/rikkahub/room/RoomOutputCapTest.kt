package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Brevity that holds: room side talk gets a small output cap; the host, named, replies, tasks and "in detail" do not. */
class RoomOutputCapTest {

    private val cap = RoomOutputCap.CHAT_TOKENS

    @Test
    fun `side talk is capped`() {
        listOf(
            WakeReason.CHIME, WakeReason.REACT, WakeReason.ADDRESSED, WakeReason.INVITED,
            WakeReason.OPEN_FLOOR, WakeReason.STANDUP,
        ).forEach { reason ->
            assertEquals(reason.name, cap, RoomOutputCap.capFor(reason, "where should we eat?", current = null))
        }
    }

    @Test
    fun `the host, a member the owner named, a reply to him, a whisper and team work keep their own cap`() {
        listOf(
            WakeReason.HOST, WakeReason.RAISED_HAND, WakeReason.WAVE, WakeReason.MENTIONED, WakeReason.REPLY, WakeReason.EVERYONE, WakeReason.WHISPER, WakeReason.CONTINUED,
            WakeReason.PANEL_STANCE, WakeReason.PANEL_SYNTHESIS,
            WakeReason.TASK_PLAN, WakeReason.TASK_WORK, WakeReason.TASK_CHECK, WakeReason.TASK_REVIEW, WakeReason.TASK_FINAL,
        ).forEach { reason ->
            assertNull(reason.name, RoomOutputCap.capFor(reason, "where should we eat?", current = null))
            assertEquals(reason.name, 8_000, RoomOutputCap.capFor(reason, "where should we eat?", current = 8_000))
        }
        assertNull("a 1:1 turn has no wake", RoomOutputCap.capFor(null, "hi", current = null))
    }

    @Test
    fun `asking for detail lifts the cap`() {
        assertTrue(RoomOutputCap.asksForDetail("Explain it in detail please"))
        assertTrue(RoomOutputCap.asksForDetail("Step by step, how do I do it?"))
        assertTrue(RoomOutputCap.asksForDetail("Bunu ətraflı izah et"))
        assertTrue(RoomOutputCap.asksForDetail("Расскажи подробно"))
        assertFalse(RoomOutputCap.asksForDetail("Which hotel near the old town?"))
        assertEquals(2_000, RoomOutputCap.capFor(WakeReason.CHIME, "walk me through it step by step", current = 2_000))
    }

    @Test
    fun `a smaller cap of the member's own stays`() {
        assertEquals(200, RoomOutputCap.capFor(WakeReason.CHIME, "hm?", current = 200))
        assertEquals(cap, RoomOutputCap.capFor(WakeReason.CHIME, "hm?", current = 16_000))
        assertEquals(cap, RoomOutputCap.capFor(WakeReason.CHIME, "hm?", current = 0))
    }

    @Test
    fun `a thinking turn keeps its thinking budget on top of the cap`() {
        assertEquals(0, RoomOutputCap.thinkingBudget(modelThinks = false, level = ReasoningLevel.HIGH))
        assertEquals(0, RoomOutputCap.thinkingBudget(modelThinks = true, level = ReasoningLevel.OFF))
        assertEquals(ReasoningLevel.LOW.budgetTokens, RoomOutputCap.thinkingBudget(modelThinks = true, level = ReasoningLevel.LOW))
        assertEquals(RoomOutputCap.AUTO_THINKING_TOKENS, RoomOutputCap.thinkingBudget(modelThinks = true, level = ReasoningLevel.AUTO))
        assertEquals(
            cap + ReasoningLevel.LOW.budgetTokens,
            RoomOutputCap.capFor(WakeReason.CHIME, "hm?", current = null, thinkingBudget = ReasoningLevel.LOW.budgetTokens),
        )
    }
}
