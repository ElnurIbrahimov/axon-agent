package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team, process-death safety: a child chat's scopes live in memory while its headless
 * mark persists. Anything that sends into an existing child again (a resume) must first re-apply
 * headless with no approval channel, unattended-only, its tool scope, its step cap and its
 * persona; sent without them, the child would run with the full tool surface and auto-approve.
 * The gate re-applies them all and refuses to send unless every one is in place.
 */
class SubAgentResumeScopeTest {

    private fun tool(name: String) = Tool(name = name, description = "", execute = { emptyList() })

    private fun plan(tools: List<String>? = null) = SubAgentChildPlan(
        profile = SubAgentProfile(name = "Scout"),
        childAssistantId = Uuid.random(),
        linkedAssistantId = null,
        systemPrompt = "You are Scout.",
        chatModelId = null,
        memoryEnabled = false,
        tools = tools,
        readsWeb = false,
        maxTrips = 7,
        timeoutSeconds = 300,
        maxTokensPerRun = 10_000,
    )

    @Test
    fun `a resume re-applies every scope before anything is sent`() = runBlocking {
        val child = Uuid.random()
        val plan = plan(tools = listOf("search_web"))
        var sent = false
        try {
            SubAgentChildGate.resume(child, SubAgentChildGate.Scope("run-1", plan, webTools = emptySet())) {
                // Checked at the moment of sending, not after.
                assertTrue("headless, no approval channel", HeadlessConversations.shouldAutoApprove(child))
                assertTrue("only what it may run unattended", HeadlessConversations.isUnattendedOnly(child))
                assertEquals("its tool scope", setOf("search_web"), SubAgentToolScopes.allowed(child))
                assertEquals(
                    listOf("search_web"),
                    SubAgentToolScopes.filter(child, listOf(tool("search_web"), tool("send_sms"), tool("read_file"))).map { it.name },
                )
                assertEquals("its step cap", 7, ToolRuntimeLimits.effectiveMaxToolSteps(child.toString()))
                assertEquals("its persona", "You are Scout.", SubAgentChildren.entry(child)?.systemPrompt)
                assertEquals("its token cap", 10_000, SubAgentChildren.entry(child)?.maxTokensPerRun)
                sent = true
            }
            assertTrue(sent)
        } finally {
            SubAgentChildGate.disarm(child)
        }
    }

    @Test
    fun `a child missing any piece of its scope is not armed`() {
        val plan = plan()
        val scope = SubAgentChildGate.Scope("run-1", plan, emptySet())
        val pieces: List<Pair<String, (Uuid) -> Unit>> = listOf(
            "headless" to { id: Uuid ->
                HeadlessConversations.unmark(id)
                HeadlessConversations.markUnattendedOnly(id)
            },
            "unattended-only" to { id: Uuid ->
                HeadlessConversations.unmark(id)
                HeadlessConversations.mark(id)
            },
            "tool scope" to { id: Uuid -> SubAgentToolScopes.remove(id) },
            "step cap" to { id: Uuid -> ToolRuntimeLimits.clearConversationMaxToolSteps(id.toString()) },
            "persona" to { id: Uuid -> SubAgentChildren.remove(id) },
        )
        pieces.forEach { (piece, drop) ->
            val child = Uuid.random()
            try {
                SubAgentChildGate.arm(child, scope)
                assertTrue(SubAgentChildGate.isArmed(child, plan))
                drop(child)
                assertFalse("missing the $piece, the child must not be armed", SubAgentChildGate.isArmed(child, plan))
            } finally {
                SubAgentChildGate.disarm(child)
            }
        }
    }

    @Test
    fun `a child left over from a dead process is not armed, and resume arms it`() = runBlocking {
        // What a restart leaves: the persisted headless mark, none of the in-memory scopes.
        val child = Uuid.random()
        val plan = plan()
        HeadlessConversations.mark(child)
        try {
            assertFalse(SubAgentChildGate.isArmed(child, plan))
            assertTrue(
                "without a scope it would see every tool",
                SubAgentToolScopes.filter(child, listOf(tool("send_sms"))).isNotEmpty(),
            )
            var sent = false
            SubAgentChildGate.resume(child, SubAgentChildGate.Scope("run-1", plan, emptySet())) { sent = true }
            assertTrue(sent)
            assertTrue(SubAgentChildGate.isArmed(child, plan))
            assertTrue("the default narrow scope now drops unattended-forbidden tools",
                SubAgentToolScopes.filter(child, listOf(tool("workspace_shell"))).isEmpty())
        } finally {
            SubAgentChildGate.disarm(child)
        }
        assertFalse(HeadlessConversations.isHeadless(child))
        assertFalse(SubAgentChildren.isChild(child))
    }
}
