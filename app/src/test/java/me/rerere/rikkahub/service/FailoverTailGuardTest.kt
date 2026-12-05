package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** deep-10 01-F2 - the failover tail guard: never merge a new model's answer into a partial. */
class FailoverTailGuardTest {

    @Test
    fun `no trailing message allows failover`() {
        assertTrue(canFailoverFromTail(null))
    }

    private val narration = UIMessagePart.Text("Let me open Chrome first.")
    private val toolRound = UIMessagePart.Tool(
        toolCallId = "t1",
        toolName = "launch_app",
        input = "{}",
        output = listOf(UIMessagePart.Text("ok")),
    )

    @Test
    fun `text an earlier step wrote does not block failover of a later step`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(narration, toolRound, UIMessagePart.Reasoning("thinking")))
        val mark = me.rerere.rikkahub.data.ai.StepStartMark(tailId = reply.id, partCount = 2)
        assertTrue(canFailoverFromTail(reply, mark))
        // Without a mark the old whole-message rule still applies.
        assertFalse(canFailoverFromTail(reply))
    }

    @Test
    fun `text the failed step wrote still blocks failover`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(narration, toolRound, UIMessagePart.Text("Half an ans")))
        assertFalse(canFailoverFromTail(reply, me.rerere.rikkahub.data.ai.StepStartMark(reply.id, 2)))
    }

    @Test
    fun `a reply the failed step created is judged whole`() {
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("partial")))
        assertFalse(canFailoverFromTail(reply, me.rerere.rikkahub.data.ai.StepStartMark(tailId = null, partCount = 0)))
    }

    @Test
    fun `a user tail allows failover`() {
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))
        assertTrue(canFailoverFromTail(user))
    }

    @Test
    fun `an unfinished assistant text tail blocks failover`() {
        val partial = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("half a sen")))
        assertFalse(canFailoverFromTail(partial))
    }

    @Test
    fun `a text-free tool round allows failover`() {
        val executed = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = "web_search",
            input = "{}",
            output = listOf(UIMessagePart.Text("results")),
        )
        assertTrue(canFailoverFromTail(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executed))))
    }

    @Test
    fun `a tool-bearing tail with partial text blocks failover`() {
        val executed = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = "web_search",
            input = "{}",
            output = listOf(UIMessagePart.Text("results")),
        )
        val partial = UIMessagePart.Text("half a follow-up sen")
        assertFalse(canFailoverFromTail(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executed, partial))))
    }

    // 2026-10-22 ten-lens L01-5 - a tail that carries only thinking used to be ineligible
    // (the guard demanded an EXECUTED tool), so a model that died after its reasoning block
    // ended the turn with nothing to show.
    @Test
    fun `a reasoning-only tail allows failover`() {
        val reasoning = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning = "thinking...")),
        )
        assertTrue(canFailoverFromTail(reasoning))
    }

    @Test
    fun `an empty assistant tail allows failover`() {
        assertTrue(canFailoverFromTail(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())))
    }

    @Test
    fun `a tool awaiting approval blocks failover`() {
        val pending = UIMessagePart.Tool(
            toolCallId = "t2",
            toolName = "write_text_file",
            input = "{}",
            approvalState = me.rerere.ai.ui.ToolApprovalState.Pending,
        )
        assertFalse(canFailoverFromTail(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pending))))
    }
}
