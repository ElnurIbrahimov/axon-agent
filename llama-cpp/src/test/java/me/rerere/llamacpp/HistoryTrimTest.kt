package me.rerere.llamacpp

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTrimTest {

    private fun conversation(turns: Int) = (1..turns).map { UIMessage.user("message number $it") }

    @Test
    fun `the cut holds still for many turns so the cached prefix survives`() {
        // F6: one more old turn dropped per request moved the prompt's start every turn, and the
        // runtime re-read the whole prompt each time.
        val budget = 2_000
        val starts = (40..80).map { turns ->
            val messages = conversation(turns)
            val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = budget)
            assertTrue("fits the budget at $turns turns", trimmed.size == 1 || trimmed.joinToString { it.toText() }.length < budget)
            messages.indexOf(trimmed.first())
        }
        val moves = starts.zipWithNext().count { (a, b) -> a != b }
        assertTrue("the start moved $moves times over ${starts.size} turns: $starts", moves <= starts.size / 4)
    }

    @Test
    fun `a conversation inside the budget is untouched`() {
        val messages = conversation(3)
        assertEquals(messages, ChatRequestMapper.trimToBudget(messages, budgetBytes = 100_000))
    }

    @Test
    fun `oldest turns are dropped first when the budget is exceeded`() {
        val messages = conversation(50)
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 200)
        assertTrue("must drop something", trimmed.size < messages.size)
        assertTrue("the newest turn must survive", trimmed.last() == messages.last())
        assertTrue("the oldest turn must be gone", !trimmed.contains(messages.first()))
    }

    @Test
    fun `the newest turn is never dropped even if it alone exceeds the budget`() {
        // Dropping it would send an empty conversation, which is worse than a
        // prompt that overflows and produces a readable error.
        val messages = conversation(5)
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 1)
        assertEquals(1, trimmed.size)
        assertEquals(messages.last(), trimmed.first())
    }

    @Test
    fun `a system message must not push out the only user turn`() {
        // Regression: the old loop stopped at working.size > 1, so [system, user]
        // over budget dropped the user turn (the only droppable message) and left
        // just the system message. conversation(5) above never caught this because
        // it has no system message, so the survivor happened to be the newest turn
        // by coincidence, not because the system-present case was exercised.
        val messages = listOf(
            UIMessage.system("s".repeat(10_000)),
            UIMessage.user("hi"),
        )
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 50)
        assertTrue(
            "a user-role message must survive trimming",
            trimmed.any { it.role == MessageRole.USER },
        )
        assertEquals(messages, trimmed)
    }

    @Test
    fun `the system prompt is not measured against the history's budget`() {
        // The planner reserved the system prompt's bytes out of this budget already: measured
        // again here, a long one left room for nothing but the newest message.
        val history = listOf(
            UIMessage.user("first question from Ada"),
            UIMessage.assistant("first answer"),
            UIMessage.user("second question from Ada"),
        )
        val messages = listOf(UIMessage.system("s".repeat(5_000))) + history
        val historyOnly = JSONObject(ChatRequestMapper.toRequestJson(history, emptyList()))
            .getJSONArray("messages").toString().length

        assertEquals(messages, ChatRequestMapper.trimToBudget(messages, budgetBytes = historyOnly))
    }

    @Test
    fun `the newest turn survives when older turns sit behind a system message`() {
        val messages = listOf(
            UIMessage.system("s".repeat(10_000)),
            UIMessage.user("first"),
            UIMessage.assistant("second"),
            UIMessage.user("third"),
        )
        val trimmed = ChatRequestMapper.trimToBudget(messages, budgetBytes = 50)
        assertTrue(
            "a user-role message must survive trimming",
            trimmed.any { it.role == MessageRole.USER },
        )
        assertEquals(messages.first(), trimmed.first())
        assertEquals(messages.last(), trimmed.last())
    }
}
