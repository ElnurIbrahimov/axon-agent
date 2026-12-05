package me.rerere.rikkahub.subagent

import java.io.File
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 04-F1 - `subagent_dispatch(tools=[...])` is a privilege boundary the dispatching
 * model asked for; before this the argument was parsed, stored and echoed but NEVER applied
 * (the child ran on the parent's full tool surface). These pins cover the scope semantics
 * plus both wiring ends: SubAgentEngine sets/clears the scope around a run, and ChatService
 * consults it where a conversation's tools are assembled.
 */
class SubAgentToolScopesTest {

    private fun tool(name: String) = Tool(
        name = name,
        description = "",
        execute = { emptyList() },
    )

    @Test
    fun `a scoped conversation keeps only the requested tools`() {
        val conv = Uuid.random()
        SubAgentToolScopes.set(conv, listOf("web_search", " read_url ", ""))
        try {
            assertEquals(setOf("web_search", "read_url"), SubAgentToolScopes.allowed(conv))
            val filtered = SubAgentToolScopes.filter(
                conv,
                listOf(tool("web_search"), tool("web_fetch"), tool("read_url")),
            )
            assertEquals(listOf("web_search", "read_url"), filtered.map { it.name })
        } finally {
            SubAgentToolScopes.remove(conv)
        }
    }

    @Test
    fun `an unscoped conversation keeps every tool`() {
        val conv = Uuid.random()
        assertNull(SubAgentToolScopes.allowed(conv))
        val tools = listOf(tool("a"), tool("b"))
        assertEquals(2, SubAgentToolScopes.filter(conv, tools).size)
    }

    @Test
    fun `an empty allowlist means no tools at all`() {
        val conv = Uuid.random()
        SubAgentToolScopes.set(conv, emptyList())
        try {
            assertTrue(SubAgentToolScopes.filter(conv, listOf(tool("a"))).isEmpty())
        } finally {
            SubAgentToolScopes.remove(conv)
        }
    }

    @Test
    fun `a default-narrow conversation keeps safe tools and drops gated ones`() {
        // Ten-lens 2026-10-11 L10-06 - a dispatch without an explicit tools list used to
        // inherit the parent's entire surface; it now keeps everything except the
        // always-approval / unattended-forbidden sets and MCP tools.
        val conv = Uuid.random()
        SubAgentToolScopes.setDefaultNarrow(conv)
        try {
            val names = SubAgentToolScopes.filter(
                conv,
                listOf(
                    tool("web_search"),          // safe read
                    tool("read_url"),            // safe read
                    tool("workspace_shell"),     // UNATTENDED_FORBIDDEN
                    tool("eval_javascript"),     // NO_ALWAYS_ALLOW
                    tool("mcp__abc__thing"),     // MCP, always per-call gated
                ),
            ).map { it.name }
            assertEquals(listOf("web_search", "read_url"), names)
        } finally {
            SubAgentToolScopes.remove(conv)
        }
        // R4.3: the always-ask reads go too, and inherited web grants never sit beside a private read.
        SubAgentToolScopes.setDefaultNarrow(conv)
        me.rerere.rikkahub.data.ai.tools.HeadlessConversations.inheritTools(conv, setOf("web_fetch"))
        try {
            val withPrivate = SubAgentToolScopes.filter(
                conv,
                listOf(tool("read_file"), tool("list_contacts"), tool("memory_search"), tool("web_fetch")),
            ).map { it.name }
            assertEquals(listOf("memory_search"), withPrivate)
            val withoutPrivate = SubAgentToolScopes.filter(conv, listOf(tool("web_search"), tool("web_fetch"))).map { it.name }
            assertEquals(listOf("web_search", "web_fetch"), withoutPrivate)
        } finally {
            SubAgentToolScopes.remove(conv)
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.unmark(conv)
        }
        // A later explicit set() overrides the narrow marker.
        SubAgentToolScopes.set(conv, listOf("web_search"))
        try {
            assertTrue(SubAgentToolScopes.filter(conv, listOf(tool("read_url"))).isEmpty())
        } finally {
            SubAgentToolScopes.remove(conv)
        }
    }

    @Test
    fun `the engine scopes the run and clears it afterwards`() {
        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")
        // The engine arms and disarms the child through SubAgentChildGate (the same code a resume uses).
        val gate = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentOverlay.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("SubAgentChildGate.arm(runConversation.id, childScope)"))
        assertTrue(engine.contains("SubAgentChildGate.disarm(runConversation.id)"))
        assertTrue(
            "the gate must register the run's tools as a scope",
            gate.contains("SubAgentToolScopes.set(conversationId, it)"),
        )
        assertTrue(
            "a dispatch without tools gets the safe default (ten-lens L10-06)",
            gate.contains("SubAgentToolScopes.setDefaultNarrow(conversationId)"),
        )
        assertTrue(
            "the gate must clear the scope when the run ends",
            gate.contains("SubAgentToolScopes.remove(conversationId)"),
        )
        assertTrue(
            "the run's system_prompt must be applied to the effective task",
            engine.contains("request.systemPrompt?.trim()"),
        )
    }

    @Test
    fun `ChatService consults the scope at both tool-assembly sites`() {
        // I8.4 - the rerun assembly site moved to ChatApprovalController.
        // dig 01 F9.1 - the two assembly sites now share ONE builder in the approval
        // controller; the scope filter lives there, and both entry points call the builder.
        val svc = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        val approval = (repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText() + repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAssembly.kt").readText()).replace("\r\n", "\n")
        val sites = Regex("SubAgentToolScopes\\.filter\\(conversationId").findAll(svc + approval).count()
        assertEquals("the shared builder carries the single scope filter", 1, sites)
        assertTrue("generation path must use the shared builder", svc.contains("toolAssembly.buildConversationTools("))
        assertTrue("rerun path must use the shared builder", approval.contains("buildConversationTools("))
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }
}
