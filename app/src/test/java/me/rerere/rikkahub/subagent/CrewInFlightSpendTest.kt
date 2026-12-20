package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomSpend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9 (B7 review deferral): a crew chat's daily limit counted only the helpers that had ended (a run
 * is booked into the chat's spend when it ends), so a lead could keep dispatching while earlier
 * helpers were still spending, and the chat went past its limit. The helpers still working count now.
 */
class CrewInFlightSpendTest {

    private val day = "2026-12-16"

    private fun run(id: String, parent: String, child: String?) = SubAgentRun(
        id = id,
        parentChatId = parent,
        parentAssistantId = "lead",
        label = id,
        task = "look it up",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = SubAgentStatus.RUNNING,
        startedAtMs = 0L,
        childConversationId = child,
    )

    @Test
    fun `what this chat's working helpers spent so far, and nobody else's`() {
        val runs = listOf(run("a", "crew", "child-a"), run("b", "crew", "child-b"), run("c", "other", "child-c"), run("d", "crew", null))
        val live = mapOf(
            "child-a" to SubAgentBudget.Spend(tokens = 1_000, usd = 0.20),
            "child-b" to SubAgentBudget.Spend(tokens = 30_000, usd = 0.0),
            "child-c" to SubAgentBudget.Spend(tokens = 9_000, usd = 0.90),
        )

        val spent = SubAgentSpend.inFlightSpend(runs, "crew") { live[it] ?: SubAgentBudget.Spend() }

        assertEquals(0.20, spent.usd, 1e-12)
        assertEquals(31_000L, spent.tokens)
        assertEquals("an unpriced model's tokens count against the allowance", 30_000L, spent.unpricedTokens)
    }

    @Test
    fun `a crew chat under its limit on what is booked is over it with its helpers still working`() {
        val config = RoomConfig(kind = RoomKind.WORK, spend = RoomSpend(day = day, usd = 0.30))
        assertFalse(config.overBudget(day))
        assertTrue(config.overBudget(day, inFlight = RoomSpend(usd = 0.25)))
    }
}
