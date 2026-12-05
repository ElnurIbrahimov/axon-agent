package me.rerere.rikkahub.subagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: the roster lives only in the dispatch tool's description and its `agent`
 * parameter. Both are deterministic (roster order, no counts, budgets or times), so the cached
 * prefix changes only when he edits the roster.
 */
class SubAgentDescriptionStableTest {

    private val scout = SubAgentProfile(name = "Scout", description = "Web research\nwith sources")
    private val critic = SubAgentProfile(name = "Critic", description = "Checks claims", autoDelegate = false)
    private val quant = SubAgentProfile(name = "Quant", description = "")

    @Test
    fun `two builds are byte-identical`() {
        val agents = listOf(scout, critic, quant)
        assertEquals(subagentDispatchDescription(agents), subagentDispatchDescription(agents.map { it.copy() }))
        assertEquals(subagentDispatchSchema(agents.map { it.name }), subagentDispatchSchema(agents.map { it.name }))
    }

    @Test
    fun `the roster is listed in roster order with what each is good at`() {
        val text = subagentDispatchDescription(listOf(scout, critic, quant))
        val scoutAt = text.indexOf("- Scout: Web research with sources")
        val criticAt = text.indexOf("- Critic: Checks claims (only when the owner names it)")
        val quantAt = text.indexOf("- Quant: no description")
        assertTrue(text, scoutAt in 0 until criticAt && criticAt < quantAt)
        assertFalse("an auto-delegate agent carries no owner-only note", text.contains("Scout: Web research with sources (only"))
        assertTrue("teams are for independent sub-tasks, usually 2-3", text.contains("usually 2-3"))
        assertFalse("no roster, no roster block", subagentDispatchDescription(emptyList()).contains("Your sub-agents"))
    }

    @Test
    fun `the tool carries no live data`() {
        val text = subagentDispatchDescription(listOf(scout))
        listOf("running", "queued", "tokens left", "today").forEach { live ->
            assertFalse("no live word '$live' in the description", text.contains(live, ignoreCase = true))
        }
    }

    @Test
    fun `timeout_seconds says the turn budget caps it`() {
        // Up to 1800 was accepted and then silently cut to the turn budget (10 min by default).
        val schema = subagentDispatchSchema(emptyList()) as InputSchema.Obj
        val timeout = (schema.properties["timeout_seconds"] as JsonObject)["description"] as? JsonPrimitive
        assertTrue("$timeout", timeout?.content.orEmpty().contains("turn budget"))
    }

    @Test
    fun `tasks has an items schema and agent names are an enum in roster order`() {
        val schema = subagentDispatchSchema(listOf("Scout", "Critic")) as InputSchema.Obj
        val tasks = schema.properties["tasks"] as JsonObject
        assertEquals("array", (tasks["type"] as JsonPrimitive).content)
        val items = tasks["items"] as JsonObject
        val itemAgent = (items["properties"] as JsonObject)["agent"] as JsonObject
        assertEquals(listOf("Scout", "Critic"), (itemAgent["enum"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals(listOf("Scout", "Critic"), ((schema.properties["agent"] as JsonObject)["enum"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals(listOf("all", "any"), ((schema.properties["wait"] as JsonObject)["enum"] as JsonArray).map { (it as JsonPrimitive).content })
        val noRoster = subagentDispatchSchema(emptyList()) as InputSchema.Obj
        assertFalse(noRoster.properties.containsKey("agent"))
    }
}
