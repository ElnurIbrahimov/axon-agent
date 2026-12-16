package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team, B7 Crew: an assistant hands work to its own seats only (the shared library became
 * seats, B7a). A disabled seat does not exist, and two seats with one name never resolve to
 * whichever came first.
 */
class SubAgentRosterResolutionTest {

    private val scout = SubAgentProfile(name = "Scout", description = "web research", systemPrompt = "roster scout")
    private val critic = SubAgentProfile(name = "Critic", description = "checks claims")
    private val retired = SubAgentProfile(name = "Retired", enabled = false)

    private fun resolved(result: SubAgentProfileResolver.Result) = (result as SubAgentProfileResolver.Result.Resolved).profile

    @Test
    fun `a name resolves on the roster, in any case`() {
        assertEquals(scout.id, resolved(SubAgentRoster.resolve("SCOUT", roster = listOf(scout, critic))).id)
        assertEquals(critic.id, resolved(SubAgentRoster.resolve("critic", listOf(scout, critic))).id)
    }

    @Test
    fun `the roster keeps its order, without disabled or nameless seats`() {
        val merged = SubAgentRoster.merged(listOf(critic, retired, SubAgentProfile(name = "  "), scout))
        assertEquals(listOf("Critic", "Scout"), merged.map { it.name })
    }

    @Test
    fun `a disabled seat is hidden`() {
        val failed = SubAgentRoster.resolve("Retired", listOf(retired))
        assertTrue(failed is SubAgentProfileResolver.Result.Failed)
        assertEquals(emptyList<SubAgentProfile>(), SubAgentRoster.merged(listOf(scout.copy(enabled = false), retired)))
    }

    @Test
    fun `a duplicate name is a loud error`() {
        val twin = SubAgentProfile(name = "scout", systemPrompt = "the other one")
        val failed = SubAgentRoster.resolve("Scout", listOf(scout, twin)) as SubAgentProfileResolver.Result.Failed
        assertTrue(failed.message, failed.message.contains("multiple"))
    }

    @Test
    fun `an unknown name fails and lists the reachable seats`() {
        val failed = SubAgentRoster.resolve("Ghost", listOf(scout, critic)) as SubAgentProfileResolver.Result.Failed
        assertTrue(failed.message, failed.message.contains("Scout") && failed.message.contains("Critic"))
    }

    @Test
    fun `only an enabled, named roster entry counts as a roster, and it brings the crew-task board tools`() {
        assertTrue(SubAgentRoster.hasEnabled(listOf(scout)))
        assertTrue(!SubAgentRoster.hasEnabled(listOf(retired, SubAgentProfile(name = "  "))))
        // B7: the board tools a 1:1 crew task needs are never behind tool_search for a lead.
        assertEquals(setOf("subagent_dispatch", "room_task", "room_board"), SubAgentRoster.coreFor(Assistant(subAgents = listOf(scout))))
        assertEquals(emptySet<String>(), SubAgentRoster.coreFor(Assistant(subAgents = listOf(retired))))
    }
}
