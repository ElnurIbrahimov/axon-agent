package me.rerere.rikkahub.subagent

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.MemberState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: what the in-chat team card shows for one member is derived from its child chat:
 * its state, the tool it is running, its own plan, its step count, the last words it wrote, its
 * tokens, and how many searches and page reads it did.
 */
class SubAgentLiveReducerTest {

    private val base = MemberLive(
        runId = "run-1",
        teamId = "call-1",
        parentToolCallId = "call-1",
        agentId = "scout",
        agentName = "Scout",
        state = MemberState.QUEUED,
        startedAtMs = 1_000L,
    )

    private val brief = UIMessage.user("Find papers on test-time training for ARC.")

    private fun call(name: String, input: String = "{}", output: String? = "ok") = UIMessagePart.Tool(
        toolCallId = "$name-${input.hashCode()}",
        toolName = name,
        input = input,
        output = output?.let { listOf(UIMessagePart.Text(it)) }.orEmpty(),
    )

    private fun reply(vararg parts: UIMessagePart, usage: TokenUsage? = null) =
        UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList(), usage = usage)

    private fun reduce(messages: List<UIMessage>, status: SubAgentStatus = SubAgentStatus.RUNNING, queued: Boolean = false, reported: Long = 0) =
        SubAgentLiveReducer.reduce(base, messages, status, queued = queued, reportedTokens = reported, nowMs = 9_000L)

    @Test
    fun `waiting for a slot is queued, and the brief alone is thinking`() {
        assertEquals(MemberState.QUEUED, reduce(emptyList(), SubAgentStatus.PENDING, queued = true).state)
        assertEquals(MemberState.THINKING, reduce(listOf(brief)).state)
    }

    @Test
    fun `a call in flight is the tool state with the tool's name`() {
        val live = reduce(listOf(brief, reply(call("search_web", output = null))))
        assertEquals(MemberState.TOOL, live.state)
        assertEquals("search_web", live.activity)
        assertNull("no end time while it works", live.endedAtMs)
    }

    @Test
    fun `text after the work is writing, with the last words as its tail`() {
        val long = "word ".repeat(80) + "the final line"
        val live = reduce(listOf(brief, reply(call("search_web"), UIMessagePart.Text(long))))
        assertEquals(MemberState.WRITING, live.state)
        assertNull(live.activity)
        assertTrue(live.tail.endsWith("the final line"))
        assertTrue("about two lines", live.tail.length <= 161)
    }

    @Test
    fun `a short reply, or one that starts like a room pass, is writing too`() {
        // Rooms hold back short or PASS-like words; a team member's own card holds nothing back.
        listOf("Done.", "Skipping the cache.", "Pass the token on.").forEach { text ->
            assertEquals(text, MemberState.WRITING, reduce(listOf(brief, reply(UIMessagePart.Text(text)))).state)
        }
    }

    @Test
    fun `plan, steps, searches and reads come from what it actually ran`() {
        val plan = """{"plan":[{"step":"search","status":"done"},{"step":"read","status":"in_progress"},{"step":"write","status":"pending"}]}"""
        val live = reduce(
            listOf(
                brief,
                reply(
                    call("update_plan", plan),
                    call("search_web", """{"q":"a"}"""),
                    call("search_web", """{"q":"b"}"""),
                    call("web_fetch", """{"url":"https://arxiv.org/abs/1"}"""),
                    call("web_fetch", """{"url":"https://x"}""", output = """{"error":"http_404"}"""),
                    call("web_extract", """{"url":"https://y"}""", output = null),
                ),
            ),
        )
        assertEquals(1, live.planDone)
        assertEquals(3, live.planTotal)
        assertEquals("executed calls, the plan excluded", 4, live.steps)
        assertEquals(2, live.searches)
        assertEquals("a failed read and one still running do not count", 1, live.sourcesRead)
    }

    @Test
    fun `tokens are the larger of the messages' usage and the loop's own count`() {
        val messages = listOf(brief, reply(UIMessagePart.Text("done"), usage = TokenUsage(promptTokens = 900, completionTokens = 100)))
        assertEquals(1_000L, reduce(messages).tokens)
        assertEquals(5_000L, reduce(messages, reported = 5_000L).tokens)
    }

    @Test
    fun `the end states map to done, failed and stopped, with an end time`() {
        val messages = listOf(brief, reply(UIMessagePart.Text("done")))
        val done = reduce(messages, SubAgentStatus.SUCCEEDED)
        assertEquals(MemberState.DONE, done.state)
        assertEquals(9_000L, done.endedAtMs)
        assertEquals(MemberState.FAILED, reduce(messages, SubAgentStatus.TIMED_OUT).state)
        assertEquals(MemberState.FAILED, reduce(messages, SubAgentStatus.FAILED).state)
        assertEquals(MemberState.STOPPED, reduce(messages, SubAgentStatus.CANCELLED).state)
        assertEquals("ids fixed at dispatch stay", "call-1", done.parentToolCallId)
    }

    @Test
    fun `finished runs stay readable for ten minutes, working ones always`() {
        val now = 100 * 60_000L
        val members = mapOf(
            "old" to base.copy(runId = "old", endedAtMs = now - SubAgentLive.KEEP_FINISHED_MS - 1),
            "recent" to base.copy(runId = "recent", endedAtMs = now - 60_000L),
            "working" to base.copy(runId = "working", startedAtMs = 0L),
        )
        assertEquals(setOf("recent", "working"), SubAgentLive.pruned(members, now).keys)
        assertEquals(
            listOf("working", "recent"),
            SubAgentLive.ofToolCall(SubAgentLive.pruned(members, now), "call-1").map { it.runId },
        )
    }
}
