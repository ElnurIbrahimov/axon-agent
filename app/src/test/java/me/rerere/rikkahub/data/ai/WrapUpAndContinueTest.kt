package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import me.rerere.rikkahub.service.ContinueMode
import me.rerere.rikkahub.service.continueModeFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a long task ends: a note before the limit, a summary at it, and a Continue that fits. */
class WrapUpAndContinueTest {

    private val toolRound = UIMessagePart.Tool(
        toolCallId = "t1",
        toolName = "search_web",
        input = "{}",
        output = listOf(UIMessagePart.Text("""{"results":[]}""")),
    )

    private fun reply(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test
    fun `a forced stop after a tool round needs a wrap-up, a finished reply does not`() {
        assertTrue(needsWrapUp("max_steps", listOf(reply(UIMessagePart.Text("Let me look."), toolRound))))
        assertFalse(needsWrapUp("max_steps", listOf(reply(toolRound, UIMessagePart.Text("Here is the answer.")))))
        assertFalse("not for the token cap", needsWrapUp("token_budget", listOf(reply(toolRound))))
        assertFalse(needsWrapUp(null, listOf(reply(toolRound))))
        assertTrue(wrapUpPrompt("loop_guard").contains("repeating"))
    }

    @Test
    fun `a stop the reflection takes over gets its wrap-up only when the reflection gave nothing`() {
        val narrowed = WRAP_UP_STOP_REASONS - setOf("max_steps", "loop_guard", "tool_errors")
        assertTrue("its own wrap-up reasons always", wrapUpWanted("turn_budget", narrowed, decision = null))
        assertTrue("no guidance: the summary is written", wrapUpWanted("max_steps", narrowed, decision = true))
        assertFalse("guidance: the retry follows instead", wrapUpWanted("max_steps", narrowed, decision = false))
        assertFalse("no reflection asked", wrapUpWanted("loop_guard", narrowed, decision = null))
        assertTrue(wrapUpWanted("tool_errors", WRAP_UP_STOP_REASONS, decision = null))
        assertFalse("never for the token cap", wrapUpWanted("token_budget", narrowed, decision = true))
        assertFalse(wrapUpWanted(null, WRAP_UP_STOP_REASONS, decision = true))
    }

    @Test
    fun `the steps-left note comes near the end only`() {
        assertNull(turnBudgetNote(stepsLeft = 20, maxSteps = 32, msLeft = 500_000, budgetMs = 600_000))
        assertNotNull(turnBudgetNote(stepsLeft = 6, maxSteps = 32, msLeft = 500_000, budgetMs = 600_000))
        assertNotNull("time running out", turnBudgetNote(stepsLeft = 20, maxSteps = 32, msLeft = 100_000, budgetMs = 600_000))
        assertNotNull("small budgets still get two steps' warning", turnBudgetNote(2, 5, 500_000, 600_000))
    }

    @Test
    fun `the note rides the newest tool result and is hidden from its row`() {
        val noted = withBudgetNote(listOf(reply(toolRound)), "[From the app] 2 steps left")
        val tool = noted.last().parts.single() as UIMessagePart.Tool
        assertEquals(2, tool.output.size)
        assertEquals("""{"results":[]}""", ToolResultProvenance.textForDisplay(tool.toolName, tool.output))
        assertFalse("still not an error", toolOutputIsError(tool.output))
    }

    @Test
    fun `continue fits why the reply stopped`() {
        val text = reply(toolRound, UIMessagePart.Text("Half an ans"))
        val tool = reply(UIMessagePart.Text("Opening"), toolRound)
        assertEquals(ContinueMode.TEXT, continueModeFor("truncated", tool))
        assertEquals(ContinueMode.TASK, continueModeFor("max_steps", text))
        assertEquals(ContinueMode.TEXT, continueModeFor("cancelled", text))
        assertEquals(ContinueMode.TASK, continueModeFor("cancelled", tool))
        assertNull(continueModeFor("token_budget", text))
        assertNull(continueModeFor("filtered", text))
        assertNull(continueModeFor(null, text))
    }

    @Test
    fun `a history ending in the assistant's own words is caught`() {
        assertTrue(endsInAssistantText(listOf(reply(toolRound, UIMessagePart.Text("Summary: done X")))))
        assertFalse(endsInAssistantText(listOf(reply(UIMessagePart.Text("Opening"), toolRound))))
        assertFalse(endsInAssistantText(listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi"))))))
    }

    @Test
    fun `tool calls the wrap-up made are dropped, earlier parts stay`() {
        val unrun = UIMessagePart.Tool(toolCallId = "t2", toolName = "update_plan", input = "{}")
        val after = withoutWrapUpCalls(listOf(reply(toolRound, UIMessagePart.Text("Done: X"), unrun)), partsBefore = 1)
        assertEquals(listOf(toolRound, UIMessagePart.Text("Done: X")), after.last().parts)
    }

    @Test
    fun `continue is not offered over a call without a result, and fits a cut-off answer`() {
        val unrun = UIMessagePart.Tool(toolCallId = "t2", toolName = "web_fetch", input = "{}")
        assertNull(continueModeFor("truncated", reply(UIMessagePart.Text("Half"), unrun)))
        val cut = reply(toolRound, UIMessagePart.Text("The answer is"))
        assertEquals(ContinueMode.TEXT, continueModeFor("turn_budget", cut))
        assertEquals(ContinueMode.TASK, continueModeFor("turn_budget", cut.copy(finishReason = "stop")))
    }
}
