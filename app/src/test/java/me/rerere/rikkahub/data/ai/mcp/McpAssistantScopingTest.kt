package me.rerere.rikkahub.data.ai.mcp

import me.rerere.rikkahub.data.ai.mcp.control.controlToolAssistant
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * deep-10 04-F3 - pins the per-assistant MCP exposure contract: a conversation's MCP
 * surface follows ITS assistant's allowlist - never the global assistantId pointer - so a
 * server enabled on assistant A neither leaks into B's conversations nor starves A's when
 * the pointer sits on B.
 */
class McpAssistantScopingTest {

    private val serverId: Uuid = Uuid.random()

    private fun server(enabled: Boolean = true) = McpServerConfig.StreamableHTTPServer(
        id = serverId,
        commonOptions = McpCommonOptions(
            enable = enabled,
            name = "googledrive",
            tools = listOf(
                McpTool(name = "search", enable = true),
                McpTool(name = "off", enable = false),
            ),
        ),
        url = "https://mcp.example.com/http",
    )

    private fun assistant(id: Uuid, servers: Set<Uuid> = emptySet()) =
        Assistant(id = id, mcpServers = servers)

    @Test
    fun `exposure follows the given assistant, not the global pointer`() {
        val a = assistant(Uuid.random(), setOf(serverId))
        val b = assistant(Uuid.random())
        val settings = Settings(
            assistants = listOf(a, b),
            assistantId = b.id, // the global pointer sits on B: the starvation case
            mcpServers = listOf(server()),
        )

        val forA = availableToolsFor(settings, a.id)
        assertEquals(1, forA.size)
        assertEquals("search", forA.single().third.name)
        assertTrue("B must not see A's server", availableToolsFor(settings, b.id).isEmpty())
    }

    @Test
    fun `disabled servers stay out of exposure`() {
        val a = assistant(Uuid.random(), setOf(serverId))
        val settings = Settings(
            assistants = listOf(a),
            assistantId = a.id,
            mcpServers = listOf(server(enabled = false)),
        )
        assertTrue(availableToolsFor(settings, a.id).isEmpty())
    }

    @Test
    fun `unknown assistant id yields nothing rather than defaulting to someone`() {
        val settings = Settings(
            assistants = listOf(assistant(Uuid.random(), setOf(serverId))),
            mcpServers = listOf(server()),
        )
        assertTrue(availableToolsFor(settings, Uuid.random()).isEmpty())
    }

    @Test
    fun `control tools resolve the caller first and fall back to the global pointer`() {
        val a = assistant(Uuid.random())
        val b = assistant(Uuid.random())
        val settings = Settings(assistants = listOf(a, b), assistantId = b.id)
        assertEquals(a.id, controlToolAssistant(settings, a.id).id)
        assertEquals(b.id, controlToolAssistant(settings, null).id)
        // Unknown caller id still falls back rather than crashing mid-generation.
        assertEquals(b.id, controlToolAssistant(settings, Uuid.random()).id)
    }

    // The call sites (the bad-name check, the tools a turn is offered) use the chat's own assistant:
    // TurnModelScenarioTest and TurnInputScenarioTest. The control tools act for the calling
    // assistant (mcp_list, mcp_add): LocalToolsWiringTest.
}
