package me.rerere.rikkahub.di

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 09-F1 — the MCP server detail page injects `McpSessionRegistry` via Koin, but the
 * registry is constructed inside `McpManager` and was never bound into the graph, so every
 * tap on the detail screen crashed with NoDefinitionFoundException. This pins the binding
 * contract (exposed instance + module binding + page consumer) so removing any link fails
 * loudly in CI instead of shipping a crash.
 */
class McpRegistryBindingTest {
    @Test
    fun `McpSessionRegistry is exposed, bound in Koin, and consumed by the detail page`() {
        val manager = File("src/main/java/me/rerere/rikkahub/data/ai/mcp/McpManager.kt")
        assertTrue("McpManager.kt not found at ${manager.absolutePath}", manager.isFile)
        assertTrue(
            "McpManager must expose the shared registry to DI (internal val sessionRegistry)",
            manager.readText().replace("\r\n", "\n").contains("internal val sessionRegistry"),
        )

        val module = File("src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt")
        assertTrue("DataSourceModule.kt not found at ${module.absolutePath}", module.isFile)
        assertTrue(
            "DataSourceModule must bind the shared registry instance into Koin",
            module.readText().replace("\r\n", "\n").contains("get<McpManager>().sessionRegistry"),
        )

        val page = File(
            "src/main/java/me/rerere/rikkahub/ui/pages/setting/mcp/McpServerDetailPage.kt"
        )
        assertTrue("McpServerDetailPage.kt not found at ${page.absolutePath}", page.isFile)
        assertTrue(
            "The detail page is the consumer this binding exists for",
            page.readText().replace("\r\n", "\n").contains("koinInject<McpSessionRegistry>()"),
        )
    }
}
