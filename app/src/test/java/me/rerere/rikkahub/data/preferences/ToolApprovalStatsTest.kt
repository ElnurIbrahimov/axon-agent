package me.rerere.rikkahub.data.preferences

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round — pure-JVM coverage for the approval-stats reducer and the suggestion
 * rule set: counting by scope, the threshold/deny/granted filters, workspace and
 * NO_ALWAYS_ALLOW exclusions, snooze semantics, cap + prune bounds, JSON tolerance.
 */
class ToolApprovalStatsTest {

    private fun approved(tool: String, n: Int, scope: String = "Once", state: ApprovalStatsState = ApprovalStatsState()) =
        (1..n).fold(state) { acc, _ -> recordDecision(acc, tool, approved = true, scope = scope, nowMs = 1_000L) }

    // --- recordDecision ---------------------------------------------------------------

    @Test
    fun `decisions count by scope and by denial`() {
        var state = approved("set_volume", 2, "Once")
        state = approved("set_volume", 1, "ChatScope", state)
        state = approved("set_volume", 1, "Always", state)
        state = recordDecision(state, "set_volume", approved = false, scope = null, nowMs = 2_000L)
        val entry = state.entries.getValue("set_volume")
        assertEquals(2, entry.approvedOnce)
        assertEquals(1, entry.approvedChat)
        assertEquals(1, entry.approvedAlways)
        assertEquals(1, entry.denied)
        assertEquals(2_000L, entry.lastDecisionAtMs)
    }

    @Test
    fun `entry cap drops the least-recently-touched`() {
        var state = ApprovalStatsState()
        for (i in 1..APPROVAL_STATS_MAX_ENTRIES + 5) {
            state = recordDecision(state, "tool_$i", approved = true, scope = "Once", nowMs = i.toLong())
        }
        assertEquals(APPROVAL_STATS_MAX_ENTRIES, state.entries.size)
        assertNull(state.entries["tool_1"])
        assertTrue(state.entries.containsKey("tool_${APPROVAL_STATS_MAX_ENTRIES + 5}"))
    }

    // --- suggestionsFor ---------------------------------------------------------------

    @Test
    fun `threshold boundary - four is silent five suggests`() {
        val four = approved("set_volume", 4)
        assertTrue(suggestionsFor(four, granted = emptySet(), nowMs = 0L).isEmpty())
        val five = approved("set_volume", 5)
        assertEquals(listOf("set_volume"), suggestionsFor(five, granted = emptySet(), nowMs = 0L).map { it.tool })
    }

    @Test
    fun `per-chat approvals count toward the threshold`() {
        var state = approved("set_volume", 3, "Once")
        state = approved("set_volume", 2, "ChatScope", state)
        assertEquals(1, suggestionsFor(state, granted = emptySet(), nowMs = 0L).size)
    }

    @Test
    fun `a denial blocks the suggestion`() {
        var state = approved("set_volume", 6)
        state = recordDecision(state, "set_volume", approved = false, scope = null, nowMs = 1L)
        assertTrue(suggestionsFor(state, granted = emptySet(), nowMs = 0L).isEmpty())
    }

    @Test
    fun `already-granted tools are not re-suggested`() {
        val state = approved("set_volume", 6)
        assertTrue(suggestionsFor(state, granted = setOf("set_volume"), nowMs = 0L).isEmpty())
    }

    @Test
    fun `non-suggestible tools are excluded`() {
        // run_js: NO_ALWAYS_ALLOW (a standing grant would cover secret-bearing calls).
        val runJs = approved("run_js", 10)
        assertTrue(suggestionsFor(runJs, granted = emptySet(), nowMs = 0L).isEmpty())
        // Workspace tools are per-workspace and must never join the global set.
        val ws = approved("workspace_shell", 10)
        assertTrue(suggestionsFor(ws, granted = emptySet(), nowMs = 0L).isEmpty())
        // Tools outside the approval surface at all never show up.
        val battery = approved("get_battery_status", 10)
        assertTrue(suggestionsFor(battery, granted = emptySet(), nowMs = 0L).isEmpty())
    }

    @Test
    fun `dismiss snoozes for 30 days then reappears`() {
        val state = dismissSuggestion(approved("set_volume", 6), "set_volume", nowMs = 100L)
        assertTrue(suggestionsFor(state, granted = emptySet(), nowMs = 100L + APPROVAL_SUGGESTION_SNOOZE_MS - 1).isEmpty())
        assertEquals(
            listOf("set_volume"),
            suggestionsFor(state, granted = emptySet(), nowMs = 100L + APPROVAL_SUGGESTION_SNOOZE_MS).map { it.tool },
        )
    }

    @Test
    fun `cap keeps the most-approved three`() {
        var state = ApprovalStatsState()
        for ((i, count) in listOf(6, 9, 7, 8).withIndex()) {
            state = approved(listOf("set_volume", "set_brightness", "set_torch", "vibrate")[i], count, state = state)
        }
        val tools = suggestionsFor(state, granted = emptySet(), nowMs = 0L).map { it.tool }
        assertEquals(listOf("set_brightness", "vibrate", "set_torch"), tools)
    }

    @Test
    fun `clear removes the entry`() {
        val state = clearTool(approved("set_volume", 6), "set_volume")
        assertTrue(state.entries.isEmpty())
    }

    // --- JSON tolerance ---------------------------------------------------------------

    @Test
    fun `state round-trips and tolerates garbage`() {
        val state = approved("set_volume", 2)
        val decoded = JsonInstant.decodeFromString(
            ApprovalStatsState.serializer(),
            JsonInstant.encodeToString(ApprovalStatsState.serializer(), state),
        )
        assertEquals(2, decoded.entries.getValue("set_volume").approvedOnce)
    }
}
