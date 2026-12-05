package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Batch 4 Team: three caps on what delegation spends. Per run, the agent's own token cap
 * force-stops its child like the assistant hard cap; per team, the members' caps add up; per day,
 * the sub-agent budget is counted live (finished runs from the ledger plus every child still
 * working), so a team stops mid-run instead of only at the next dispatch.
 */
class SubAgentTokenCapTest {

    @Test
    fun `the per-run cap stops a child at its own limit`() {
        assertNull(SubAgentBudget.capStop(runCap = 10_000, runTokens = 9_999, dailyTokens = 0))
        assertEquals("run_token_cap", SubAgentBudget.capStop(runCap = 10_000, runTokens = 10_000, dailyTokens = 0))
        assertNull("no cap, no stop", SubAgentBudget.capStop(runCap = null, runTokens = 9_000_000, dailyTokens = 0, dailyBudget = 0))
    }

    @Test
    fun `a spent day says it starts again tomorrow, not to raise a budget nobody can change`() {
        val exceeded = SubAgentBudget.decide(6_000_000, 5_000_000) as SubAgentBudget.Decision.Exceeded
        assertEquals(
            "sub-agent token budget for today is used up (6000000 of 5000000 tokens). It starts again tomorrow.",
            exceeded.detail,
        )
    }

    @Test
    fun `today's budget stops every child once it is spent`() {
        assertEquals("daily_budget", SubAgentBudget.capStop(runCap = null, runTokens = 1, dailyTokens = 5_000, dailyBudget = 5_000))
        assertNull(SubAgentBudget.capStop(runCap = null, runTokens = 1, dailyTokens = 4_999, dailyBudget = 5_000))
    }

    @Test
    fun `the live tally counts working children on top of the ledger`() {
        val tally = LiveTally()
        tally.refresh(ledgerTokens = 1_000)
        tally.start("a")
        tally.start("b")
        assertEquals(1_300, tally.report("a", 300))
        assertEquals(1_500, tally.report("b", 200))
        assertEquals("a child's spend never goes down", 1_500, tally.report("a", 100))
        assertEquals("unknown children are ignored", 1_500, tally.report("ghost", 9_999))

        tally.finish("a")
        assertEquals("a finished child stays counted until the ledger has it", 1_500, tally.total())
        tally.refresh(ledgerTokens = 1_300)
        assertEquals("the fresh ledger figure has a; b still works on top", 1_500, tally.total())
        assertEquals(200, tally.tokensOf("b"))
    }

    @Test
    fun `a team's members stop together once their spend reaches today's budget`() {
        // A team of three, each under its own cap, together past the day's budget.
        val tally = LiveTally()
        tally.refresh(ledgerTokens = 4_000)
        listOf("m1", "m2", "m3").forEach { tally.start(it) }
        tally.report("m1", 400)
        tally.report("m2", 400)
        val today = tally.report("m3", 300)
        assertEquals(5_100, today)
        assertEquals("daily_budget", SubAgentBudget.capStop(runCap = 1_000, runTokens = 300, dailyTokens = today, dailyBudget = 5_000))
    }

    @Test
    fun `a registered child is checked every step, any other chat never`() {
        val child = Uuid.random()
        val other = Uuid.random()
        SubAgentChildren.register(child, SubAgentChildren.Entry("run-1", "You are Scout.", maxTokensPerRun = 2_000))
        try {
            assertNull(SubAgentChildren.stepStop(child) { 1_999 })
            assertEquals("run_token_cap", SubAgentChildren.stepStop(child) { 2_000 })
            assertEquals(2_000L, SubAgentChildren.tokensOf(child))
            var asked = false
            assertNull(SubAgentChildren.stepStop(other) { asked = true; 9_000_000 })
            assertEquals("an ordinary chat does not even count its tokens", false, asked)
        } finally {
            SubAgentChildren.remove(child)
        }
        assertNull("gone with its run", SubAgentChildren.stepStop(child) { 9_000_000 })
    }
}
