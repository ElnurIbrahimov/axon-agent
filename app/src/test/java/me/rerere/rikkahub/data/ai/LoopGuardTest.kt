package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the loop guard's two non-obvious rules:
 *  - Observation tools (read_window_tree / take_screenshot) run in an act-observe cycle, so an
 *    intervening ACTION resets their repeat count: identical observes around real actions must
 *    NOT trip. This is the Aurora-Store regression: click_node -> read_window_tree repeated.
 *  - Two observers merely alternating on a frozen screen (no action) still trip, preserving the
 *    token-drain protection.
 *  - Sends and spends count every identical call in the turn regardless of what ran between;
 *    other reads and test runs count only repeats since the last new state change.
 *  - The freshness-TTL bypass treats a stale-enough identical real-time read as a refresh.
 */
class LoopGuardTest {

    private fun call(name: String, input: String = "{}", epochMs: Long = 0L) =
        PriorToolCall(name, "$name::$input", epochMs)

    private fun evaluate(prior: List<PriorToolCall>, name: String, input: String = "{}", nowMs: Long = 0L) =
        LoopGuard.evaluate(prior, name, "$name::$input", nowMs)

    /** A call that succeeded and changed something (an edit, a write, a shell run). */
    private fun change(name: String, input: String = "{}") =
        PriorToolCall(name, "$name::$input", 0L, changedState = true)

    private val pytest = "{\"command\":\"pytest\"}"

    @Test
    fun testRerun_afterEachFix_isNotALoop() {
        // The coding loop: run the tests, fix, run them again. The 4th run used to be refused.
        val prior = listOf(
            change("workspace_shell", pytest),
            change("workspace_edit_file", "{\"old\":\"a\",\"new\":\"b\"}"),
            change("workspace_shell", pytest),
            change("workspace_edit_file", "{\"old\":\"b\",\"new\":\"c\"}"),
            change("workspace_shell", pytest),
            change("workspace_edit_file", "{\"old\":\"c\",\"new\":\"d\"}"),
        )
        assertFalse(evaluate(prior, "workspace_shell", pytest).block)
    }

    @Test
    fun reRead_afterEachEdit_isNotALoop() {
        val path = "{\"path\":\"main.py\"}"
        val prior = listOf(
            call("read_file", path),
            change("termux_edit_file", "{\"n\":1}"),
            call("read_file", path),
            change("termux_edit_file", "{\"n\":2}"),
            call("read_file", path),
            change("termux_edit_file", "{\"n\":3}"),
        )
        assertFalse(evaluate(prior, "read_file", path).block)
    }

    @Test
    fun sameRun_withNothingChangedBetween_stillTrips() {
        val prior = listOf(
            change("workspace_edit_file", "{\"n\":1}"),
            change("workspace_shell", pytest),
            change("workspace_shell", pytest),
            change("workspace_shell", pytest),
        )
        assertTrue(evaluate(prior, "workspace_shell", pytest).block)
    }

    @Test
    fun aFailedEdit_isNoProgress() {
        // changedState=false: the edit errored, so the re-read sees the same file.
        val path = "{\"path\":\"main.py\"}"
        val prior = listOf(
            call("read_file", path),
            call("termux_edit_file", "{\"n\":1}"),
            call("read_file", path),
            call("read_file", path),
        )
        assertTrue(evaluate(prior, "read_file", path).block)
    }

    @Test
    fun twoCallsTakingTurns_stillTrip() {
        // A B A B ...: each changes state, but neither is new, so they do not reset each other.
        val status = "{\"command\":\"git status\"}"
        val prior = List(4) { listOf(change("workspace_shell", pytest), change("workspace_shell", status)) }.flatten()
        assertTrue(evaluate(prior, "workspace_shell", pytest).block)
    }

    @Test
    fun aSend_isStillCountedAcrossChanges() {
        val text = "{\"text\":\"hi\"}"
        val prior = listOf(
            call("send_sms", text),
            change("write_text_file", "{\"n\":1}"),
            call("send_sms", text),
            change("write_text_file", "{\"n\":2}"),
            call("send_sms", text),
        )
        assertTrue(evaluate(prior, "send_sms", text).block)
    }

    @Test
    fun subAgentStatusChecks_areNeverBlocked() {
        val id = "{\"id\":\"run-1\"}"
        val prior = List(5) { call("subagent_get", id) }
        assertFalse(evaluate(prior, "subagent_get", id).block)
        assertFalse(evaluate(List(5) { call("subagent_list") }, "subagent_list").block)
    }

    @Test
    fun stateChange_andReset_followThePolicyClass() {
        assertTrue(loopGuardChangesState("workspace_edit_file"))
        assertTrue(loopGuardChangesState("workspace_shell"))
        assertTrue(loopGuardChangesState("mcp__server__anything"))
        assertFalse(loopGuardChangesState("read_file"))
        assertFalse(loopGuardChangesState("search_web"))

        assertTrue(loopGuardRepeatResetsOnChange("read_file"))
        assertTrue(loopGuardRepeatResetsOnChange("workspace_shell"))
        assertTrue(loopGuardRepeatResetsOnChange("ssh_exec"))
        assertFalse(loopGuardRepeatResetsOnChange("send_sms"))
        assertFalse(loopGuardRepeatResetsOnChange("generate_image"))
        assertFalse(loopGuardRepeatResetsOnChange("mcp__server__anything"))
    }

    @Test
    fun observation_repeatsAroundActions_doNotTrip() {
        // click, read, click, read, click, read ... the read args are identical every time but
        // an action ran before each one, so none of them is a loop.
        val prior = listOf(
            call("click_node", "{\"node_id\":\"1:2\"}"),
            call("read_window_tree"),
            call("click_node", "{\"node_id\":\"1:3\"}"),
            call("read_window_tree"),
            call("global_action", "{\"action\":\"back\"}"),
            call("read_window_tree"),
        )
        val decision = evaluate(prior, "read_window_tree")
        assertFalse("act-observe cycle must not be a loop", decision.block)
    }

    @Test
    fun observation_onlyCountsRepeatsSinceLastAction() {
        // Three reads before the action don't count; only the single read after it does.
        val prior = listOf(
            call("read_window_tree"),
            call("read_window_tree"),
            call("read_window_tree"),
            call("click_node", "{\"node_id\":\"1:2\"}"),
            call("read_window_tree"),
        )
        val decision = evaluate(prior, "read_window_tree")
        assertFalse(decision.block)
        assertEquals(1, decision.priorOccurrences)
    }

    @Test
    fun observation_repeatedWithNoAction_trips() {
        // No action ever ran; the model is hammering the same observation on a frozen screen.
        // Use a fresh nowMs vs epoch 0 within the 5s TTL so the bypass does not fire.
        val prior = List(3) { call("take_screenshot", epochMs = 1_000L) }
        val decision = evaluate(prior, "take_screenshot", nowMs = 2_000L)
        assertTrue(decision.block)
    }

    @Test
    fun alternatingObservers_onFrozenScreen_stillTrip() {
        // screenshot/window_tree alternating with NO action between: both are observers so
        // neither resets the other, and the screenshot repeats accumulate to the threshold.
        val prior = listOf(
            call("take_screenshot", epochMs = 1_000L),
            call("read_window_tree", epochMs = 1_000L),
            call("take_screenshot", epochMs = 1_000L),
            call("read_window_tree", epochMs = 1_000L),
            call("take_screenshot", epochMs = 1_000L),
        )
        val decision = evaluate(prior, "take_screenshot", nowMs = 2_000L)
        assertTrue("alternating observers must still trip", decision.block)
    }

    @Test
    fun sideEffectingTool_countsEveryIdenticalCall_despiteActionsBetween() {
        // Re-sending the same message 3x is a loop even with other tools between; observation
        // reset does not apply to side-effecting tools.
        val sig = "{\"text\":\"hi\"}"
        val prior = listOf(
            call("telegram_send_message", sig),
            call("read_window_tree"),
            call("telegram_send_message", sig),
            call("click_node", "{\"node_id\":\"1:2\"}"),
            call("telegram_send_message", sig),
        )
        val decision = evaluate(prior, "telegram_send_message", sig)
        assertTrue(decision.block)
    }

    @Test
    fun freshnessTtlBypass_letsStaleRealtimeReadThrough() {
        // Three identical battery reads, but the most recent is older than the 30s TTL, so the
        // next one is a legitimate refresh, not a loop.
        val prior = List(3) { call("get_battery_status", epochMs = 0L) }
        val decision = evaluate(prior, "get_battery_status", nowMs = 31_000L)
        assertFalse(decision.block)
    }

    @Test
    fun freshnessTtlBypass_doesNotFireWithinTtl() {
        val prior = List(3) { call("get_battery_status", epochMs = 0L) }
        val decision = evaluate(prior, "get_battery_status", nowMs = 5_000L)
        assertTrue(decision.block)
    }

    @Test
    fun canonicalSignature_ignoresKeyOrderAndWhitespace() {
        // dig 02 #4 - {"a":1,"b":2} and { "b": 2, "a": 1 } are the same call.
        assertEquals(
            canonicalToolSignature("t", "{\"a\":1,\"b\":2}"),
            canonicalToolSignature("t", "{ \"b\": 2, \"a\": 1 }"),
        )
        assertEquals(
            canonicalToolSignature("t", "{\"a\":[1,{\"z\":2,\"y\":3}]}"),
            canonicalToolSignature("t", "{\"a\":[1,{\"y\":3,\"z\":2}]}"),
        )
        // Unparseable input falls back to the trimmed raw string.
        assertEquals("t::not json", canonicalToolSignature("t", "   not json   "))
        // Key order must NOT be normalized away inside arrays (order is semantic there).
        assertFalse(
            canonicalToolSignature("t", "{\"a\":[1,2]}") ==
                canonicalToolSignature("t", "{\"a\":[2,1]}"),
        )
    }

    @Test
    fun sameStepDuplicates_reachTheThreshold() {
        // dig 02 #4 - identical calls accepted in ONE step count toward the guard.
        val blocked = LoopGuard.evaluate(
            priorCalls = emptyList(),
            toolName = "t_x",
            signature = "t_x::{\"q\":\"same\"}",
            nowMs = 0L,
            sameStepCount = 3, // LOOP_GUARD_REPEAT_THRESHOLD (private const)
        )
        assertTrue(blocked.block)
        assertEquals(3, blocked.priorOccurrences)

        val allowed = LoopGuard.evaluate(
            priorCalls = emptyList(),
            toolName = "t_x",
            signature = "t_x::{\"q\":\"same\"}",
            nowMs = 0L,
            sameStepCount = 1,
        )
        assertFalse(allowed.block)
    }
}
