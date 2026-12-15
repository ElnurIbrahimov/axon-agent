package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.1.6 / P1.5.6 - per-server readOnly declaration.
 *
 * The declaration must be backward compatible (default false), must be a real gate for its
 * server's tools, and must never blanket-approve hardline tools.
 */
class McpReadOnlyPolicyTest {

    @Test
    fun `the declaration defaults off and old configs still decode`() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<McpCommonOptions>("""{"name":"fs"}""")
        assertFalse("undeclared servers keep per-call prompts", decoded.readOnly)
        assertTrue(
            "readOnly is persisted",
            json.encodeToString(McpCommonOptions.serializer(), McpCommonOptions(name = "ro", readOnly = true))
                .contains("\"readOnly\":true"),
        )
    }

    @Test
    fun `readOnly servers skip prompts except for hardline tools`() {
        // Ordinary MCP tool (allowsAlwaysAllow=true) on a declared read-only server.
        assertFalse(
            mcpToolRequiresApproval(
                alwaysAsk = true,
                toolNeedsApproval = false,
                serverReadOnly = true,
                allowsAlwaysAllow = true,
            ),
        )
        // The owner's own per-tool "Needs Approval" switch still asks on a read-only server.
        assertTrue(
            mcpToolRequiresApproval(
                alwaysAsk = true,
                toolNeedsApproval = true,
                serverReadOnly = true,
                allowsAlwaysAllow = true,
            ),
        )
        // Hardline name: readOnly is not a bypass.
        assertTrue(
            mcpToolRequiresApproval(
                alwaysAsk = false,
                toolNeedsApproval = false,
                serverReadOnly = true,
                allowsAlwaysAllow = false,
            ),
        )
    }

    @Test
    fun `undeclared servers keep today's behaviour`() {
        assertTrue(
            mcpToolRequiresApproval(
                alwaysAsk = true,
                toolNeedsApproval = false,
                serverReadOnly = false,
                allowsAlwaysAllow = true,
            ),
        )
        assertTrue(
            mcpToolRequiresApproval(
                alwaysAsk = false,
                toolNeedsApproval = true,
                serverReadOnly = false,
                allowsAlwaysAllow = true,
            ),
        )
        assertFalse(
            mcpToolRequiresApproval(
                alwaysAsk = false,
                toolNeedsApproval = false,
                serverReadOnly = false,
                allowsAlwaysAllow = true,
            ),
        )
    }

    @Test
    fun `a read-only server still asks before a tool that deletes or is hardline`() {
        assertFalse("deletes for good", mcpReadOnlyWaivable("delete_issue"))
        assertFalse("a hardline local name", mcpReadOnlyWaivable("write_text_file"))
        // A server's own name for a tool is read as an MCP name: camelCase and its write verbs count.
        listOf("deleteIssue", "sendEmail", "push_files", "merge_pull_request", "createOrUpdateFile").forEach {
            assertFalse(it, mcpReadOnlyWaivable(it))
        }
        assertTrue(mcpReadOnlyWaivable("list_issues"))
        assertTrue(mcpReadOnlyWaivable("getFileContents"))
        assertTrue(
            mcpToolRequiresApproval(
                alwaysAsk = true,
                toolNeedsApproval = false,
                serverReadOnly = true,
                allowsAlwaysAllow = mcpReadOnlyWaivable("delete_issue"),
            ),
        )
        assertFalse(
            mcpToolRequiresApproval(
                alwaysAsk = true,
                toolNeedsApproval = false,
                serverReadOnly = true,
                allowsAlwaysAllow = mcpReadOnlyWaivable("list_issues"),
            ),
        )
    }

    @Test
    fun `the readOnly declaration is per server`() {
        val readOnlyId = Uuid.random()
        val normalId = Uuid.random()
        val servers = listOf(
            McpServerConfig.StreamableHTTPServer(
                id = readOnlyId,
                commonOptions = McpCommonOptions(name = "docs", readOnly = true),
            ),
            McpServerConfig.StreamableHTTPServer(
                id = normalId,
                commonOptions = McpCommonOptions(name = "fs"),
            ),
        )
        assertTrue(isMcpServerReadOnly(servers, readOnlyId))
        assertFalse(isMcpServerReadOnly(servers, normalId))
        assertFalse(isMcpServerReadOnly(servers, Uuid.random()))
    }

    @Test
    fun `mcp names are hardline by default so the declaration is the only relaxation`() {
        // The central policy must keep failing closed for the opaque mcp__ surface.
        assertTrue(ToolApprovalDefaults.requiresApproval("mcp__docs__search"))
        // ...and the readOnly predicate is what the controller now consults.
        val controller = (repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt").readText() + repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAssembly.kt").readText()).replace("\r\n", "\n")
        assertTrue(controller.contains("mcpToolRequiresApproval("))
        assertTrue(controller.contains("isMcpServerReadOnly("))
        // The hardline name lists and the delete/send verbs, read off the server's own name for the
        // tool (the mcp__server__ prefix is in no list), not allowsAlwaysAllow, which refuses every mcp__ name.
        assertTrue(controller.contains("mcpReadOnlyWaivable(mcpTool.name)"))
        assertEquals(1, Regex("mcpToolRequiresApproval\\(").findAll(controller).count())

        // The declaration is editable (settings UI) and visible to the model (control list).
        val ui = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingMcpPage.kt").readText().replace("\r\n", "\n")
        assertTrue(ui.contains("commonOptions.copy(readOnly = readOnly)"))
        // The per-tool "Needs approval" switch shows only where it changes something: a read-only
        // server's waivable tool. Everywhere else the card says the tool always asks.
        assertTrue(ui.contains("showApprovalSwitch = config.commonOptions.readOnly && mcpReadOnlyWaivable(tool.name)"))
        assertTrue(ui.contains("R.string.setting_mcp_page_always_asks"))
        for (readOnly in listOf(true, false)) {
            val server = McpServerConfig.StreamableHTTPServer(
                id = Uuid.parse("abcd1234-0000-0000-0000-000000000000"),
                commonOptions = McpCommonOptions(name = "docs", readOnly = readOnly),
                url = "https://mcp.example.com/mcp",
            )
            val envelope = me.rerere.rikkahub.data.ai.mcp.control.serverViewEnvelope(server, null)
            assertEquals(readOnly.toString(), envelope["read_only"].toString())
        }
    }

    private fun repoFile(relative: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (java.io.File(dir, "settings.gradle.kts").exists()) return java.io.File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }
}
