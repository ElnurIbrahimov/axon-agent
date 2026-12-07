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
        tally.refresh(SubAgentBudget.Spend(tokens = 1_000))
        tally.start("a")
        tally.start("b")
        assertEquals(1_300L, tally.report("a", 300).tokens)
        assertEquals(1_500L, tally.report("b", 200).tokens)
        assertEquals("a child's spend never goes down", 1_500L, tally.report("a", 100).tokens)
        assertEquals("unknown children are ignored", 1_500L, tally.report("ghost", 9_999).tokens)

        tally.finish("a")
        assertEquals("a finished child stays counted until the ledger has it", 1_500L, tally.total().tokens)
        tally.refresh(SubAgentBudget.Spend(tokens = 1_300))
        assertEquals("the fresh ledger figure has a; b still works on top", 1_500L, tally.total().tokens)
        assertEquals(200L, tally.tokensOf("b"))
    }

    @Test
    fun `a team's members stop together once their spend reaches today's budget`() {
        // A team of three, each under its own cap, together past the day's budget.
        val tally = LiveTally()
        tally.refresh(SubAgentBudget.Spend(tokens = 4_000))
        listOf("m1", "m2", "m3").forEach { tally.start(it) }
        tally.report("m1", 400)
        tally.report("m2", 400)
        val today = tally.report("m3", 300)
        assertEquals(5_100L, today.tokens)
        assertEquals("daily_budget", SubAgentBudget.capStop(runCap = 1_000, runTokens = 300, dailyTokens = today.tokens, dailyBudget = 5_000))
    }

    @Test
    fun `a team stops together once today's money on pay-per-token models reaches the limit`() {
        // Well under the token budget, but $2 already spent today and two members working.
        val tally = LiveTally()
        tally.refresh(SubAgentBudget.Spend(tokens = 100_000, usd = 2.0))
        listOf("m1", "m2").forEach { tally.start(it) }
        tally.report("m1", 20_000, 0.6)
        val today = tally.report("m2", 20_000, 0.5)
        assertEquals(3.1, today.usd, 1e-9)
        assertEquals(
            "daily_money_budget",
            SubAgentBudget.capStop(runCap = null, runTokens = 20_000, dailyTokens = today.tokens, dailyUsd = today.usd),
        )
        assertNull(SubAgentBudget.capStop(runCap = null, runTokens = 20_000, dailyTokens = today.tokens, dailyUsd = 2.99))
        assertEquals("a child's money never goes down", 3.1, tally.report("m1", 20_000, 0.1).usd, 1e-9)

        tally.finish("m1")
        assertEquals("a finished child's money stays counted", 3.1, tally.total().usd, 1e-9)
    }

    @Test
    fun `a registered child is checked every step, any other chat never`() {
        val child = Uuid.random()
        val other = Uuid.random()
        SubAgentChildren.register(child, SubAgentChildren.Entry("run-1", "You are Scout.", maxTokensPerRun = 2_000))
        try {
            assertNull(SubAgentChildren.stepStop(child, tokensSoFar = { 1_999 }, usdSoFar = { 0.0 }))
            assertEquals("run_token_cap", SubAgentChildren.stepStop(child, tokensSoFar = { 2_000 }, usdSoFar = { 0.0 }))
            assertEquals(2_000L, SubAgentChildren.tokensOf(child))
            var asked = false
            assertNull(SubAgentChildren.stepStop(other, tokensSoFar = { asked = true; 9_000_000 }, usdSoFar = { asked = true; 9.0 }))
            assertEquals("an ordinary chat does not even count its spend", false, asked)
        } finally {
            SubAgentChildren.remove(child)
        }
        assertNull("gone with its run", SubAgentChildren.stepStop(child, tokensSoFar = { 9_000_000 }, usdSoFar = { 9.0 }))
    }

    @Test
    fun `a registered child stops on today's money`() {
        val child = Uuid.random()
        SubAgentChildren.register(child, SubAgentChildren.Entry("run-2", "You are Scout.", maxTokensPerRun = null))
        try {
            assertEquals(
                "daily_money_budget",
                SubAgentChildren.stepStop(child, tokensSoFar = { 1_000 }, usdSoFar = { SubAgentDefaults.DAILY_USD_BUDGET + 0.5 }),
            )
        } finally {
            SubAgentChildren.remove(child)
            // The shared tally kept this child's money: clear it so no other check sees a spent day.
            SubAgentBudget.live.refresh(SubAgentBudget.Spend())
        }
    }
}
