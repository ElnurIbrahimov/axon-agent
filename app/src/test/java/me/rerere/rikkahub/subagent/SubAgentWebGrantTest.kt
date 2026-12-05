package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: his per-agent "reads the web" grant gives that agent's runs the GET page-read
 * tools, and never together with the owner's private data: an agent with memory in its prompt,
 * or a private-read tool in its scope, gets no web grant at all.
 */
class SubAgentWebGrantTest {

    private fun tool(name: String) = Tool(name = name, description = "", execute = { emptyList() })

    private fun plan(profile: SubAgentProfile, requestTools: List<String>? = null): SubAgentChildPlan {
        val lead = Assistant(subAgents = listOf(profile))
        val result = SubAgentOverlay.plan(
            SubAgentRequest(task = "t", agentName = profile.name, tools = requestTools),
            lead,
            emptyList(),
            listOf(lead),
            emptyList(),
        )
        return (result as SubAgentOverlay.Result.Ok).plan
    }

    private val reader = SubAgentProfile(name = "Reader", readsWeb = true)

    @Test
    fun `the grant gives the GET page reads, whatever the chat allows`() {
        val plan = plan(reader)
        assertTrue(plan.readsWeb)
        assertEquals(HeadlessConversations.SUBAGENT_INHERITABLE, SubAgentOverlay.webGrant(plan, inheritedFromParent = emptySet()))
        // GET only: the grant is the inheritable read set, nothing that sends or posts.
        assertFalse(HeadlessConversations.SUBAGENT_INHERITABLE.any { it.contains("send") || it.contains("post") })
    }

    @Test
    fun `without the grant the child keeps only what the chat runs unasked`() {
        val plain = plan(SubAgentProfile(name = "Plain"))
        assertFalse(plain.readsWeb)
        assertEquals(setOf("web_fetch"), SubAgentOverlay.webGrant(plain, setOf("web_fetch")))
    }

    @Test
    fun `never together with memory`() {
        val shared = plan(reader.copy(memory = "shared"))
        assertFalse(shared.readsWeb)
        assertTrue(SubAgentOverlay.webGrant(shared, setOf("web_fetch")).isEmpty())
    }

    @Test
    fun `never together with a private read`() {
        val withMemorySearch = plan(reader.copy(tools = listOf("memory_search", "search_web")))
        assertFalse(withMemorySearch.readsWeb)
        assertEquals("the page reads are not added to its list", listOf("memory_search", "search_web"), withMemorySearch.tools)
        assertTrue(SubAgentOverlay.webGrant(withMemorySearch, setOf("web_fetch")).isEmpty())

        val listed = plan(reader.copy(tools = listOf("search_web")))
        assertTrue("an explicit list gains the page reads", listed.tools!!.containsAll(HeadlessConversations.SUBAGENT_INHERITABLE))
    }

    @Test
    fun `a listed scope also drops page reads beside a private read`() {
        val conv = Uuid.random()
        SubAgentToolScopes.set(conv, listOf("memory_search", "web_fetch", "search_web"))
        try {
            val kept = SubAgentToolScopes.filter(conv, listOf(tool("memory_search"), tool("web_fetch"), tool("search_web"))).map { it.name }
            assertEquals(listOf("memory_search", "search_web"), kept)
        } finally {
            SubAgentToolScopes.remove(conv)
        }
        SubAgentToolScopes.set(conv, listOf("web_fetch", "search_web"))
        try {
            val kept = SubAgentToolScopes.filter(conv, listOf(tool("web_fetch"), tool("search_web"))).map { it.name }
            assertEquals("no private read, the page read stays", listOf("web_fetch", "search_web"), kept)
        } finally {
            SubAgentToolScopes.remove(conv)
        }
    }
}
