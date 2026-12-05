package me.rerere.rikkahub.subagent

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: an assistant hands work to its own roster first, then to the shared library. A
 * roster entry beats a shared one of the same name, a disabled agent does not exist, and two
 * agents with one name never resolve to whichever came first.
 */
class SubAgentRosterResolutionTest {

    private val scout = SubAgentProfile(name = "Scout", description = "web research", systemPrompt = "roster scout")
    private val sharedScout = SubAgentProfile(name = "scout", description = "shared", systemPrompt = "shared scout")
    private val critic = SubAgentProfile(name = "Critic", description = "checks claims")
    private val retired = SubAgentProfile(name = "Retired", enabled = false)

    private fun resolved(result: SubAgentProfileResolver.Result) = (result as SubAgentProfileResolver.Result.Resolved).profile

    @Test
    fun `the roster beats the shared library on a name`() {
        val profile = resolved(SubAgentRoster.resolve("SCOUT", roster = listOf(scout), shared = listOf(sharedScout, critic)))
        assertEquals(scout.id, profile.id)
        // A shared agent the roster does not name is still reachable.
        assertEquals(critic.id, resolved(SubAgentRoster.resolve("critic", listOf(scout), listOf(sharedScout, critic))).id)
    }

    @Test
    fun `roster order comes first, then the shared library, without the shadowed entry`() {
        val merged = SubAgentRoster.merged(roster = listOf(critic, scout), shared = listOf(sharedScout, SubAgentProfile(name = "Quant")))
        assertEquals(listOf("Critic", "Scout", "Quant"), merged.map { it.name })
    }

    @Test
    fun `a disabled agent is hidden, and hides its shared namesake`() {
        val failed = SubAgentRoster.resolve("Retired", listOf(retired), emptyList())
        assertTrue(failed is SubAgentProfileResolver.Result.Failed)
        val offScout = scout.copy(enabled = false)
        assertTrue(
            "turning the roster's Scout off must not quietly bring the shared Scout in",
            SubAgentRoster.resolve("Scout", listOf(offScout), listOf(sharedScout)) is SubAgentProfileResolver.Result.Failed,
        )
        assertEquals(emptyList<SubAgentProfile>(), SubAgentRoster.merged(listOf(offScout, retired), emptyList()))
    }

    @Test
    fun `a duplicate name is a loud error`() {
        val twin = SubAgentProfile(name = "scout", systemPrompt = "the other one")
        val failed = SubAgentRoster.resolve("Scout", listOf(scout, twin), emptyList()) as SubAgentProfileResolver.Result.Failed
        assertTrue(failed.message, failed.message.contains("multiple"))
    }

    @Test
    fun `an unknown name fails and lists the reachable agents`() {
        val failed = SubAgentRoster.resolve("Ghost", listOf(scout), listOf(critic)) as SubAgentProfileResolver.Result.Failed
        assertTrue(failed.message, failed.message.contains("Scout") && failed.message.contains("Critic"))
    }

    @Test
    fun `only an enabled, named roster entry counts as a roster`() {
        assertTrue(SubAgentRoster.hasEnabled(listOf(scout)))
        assertTrue(!SubAgentRoster.hasEnabled(listOf(retired, SubAgentProfile(name = "  "))))
        assertEquals(setOf("subagent_dispatch"), SubAgentRoster.coreFor(Assistant(subAgents = listOf(scout))))
        assertEquals(emptySet<String>(), SubAgentRoster.coreFor(Assistant(subAgents = listOf(retired))))
    }
}
