package me.rerere.rikkahub.data.ai.mcp

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C23 part-2 - the remaining L05 wiring pins: the settings Save gate validates the
 * same rules as the tool path, JSON import applies the same guards, the control tools
 * re-validate inside their settings transforms (TOCTOU), and the detail page uses the
 * existing reconnecting resource instead of a hardcoded literal.
 */
class McpC23bWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun settingsPage() = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingMcpPage.kt").readText().replace("\r\n", "\n")

    @Test
    fun `the save gate validates url and headers too`() {
        val sp = settingsPage()
        assertTrue(sp.contains("mcpConfigCanBeSaved(config)"))
        assertTrue(sp.contains("McpUrlGuard.check(url, headless = false) is McpUrlGuard.Result.Ok"))
    }

    @Test
    fun `json import applies the same guards`() {
        val sp = settingsPage()
        assertTrue(sp.contains("McpUrlGuard.check(url, headless = false) is McpUrlGuard.Result.Reject"))
        assertTrue(sp.contains("validateHeaders(headers) is McpControlValidation.Result.Reject"))
    }

    @Test
    fun `control tools re-validate inside their settings transforms`() {
        val ct = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/mcp/control/McpControlTools.kt").readText().replace("\r\n", "\n")
        assertTrue("create TOCTOU", ct.contains("validateName(name, old.mcpServers, excludingId = null)"))
        assertTrue("update TOCTOU", ct.contains("validateName(name, s.mcpServers, excludingId = serverId.toString())"))
        val blocks = Regex("var toctouNameReject").findAll(ct).count()
        assertTrue("both handlers re-validate (found $blocks)", blocks == 2)
    }

    @Test
    fun `detail page uses the reconnecting resource and the page has no hardcoded chinese`() {
        val dn = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/mcp/McpServerDetailPage.kt").readText().replace("\r\n", "\n")
        assertTrue(dn.contains("stringResource(R.string.mcp_status_reconnecting, status.attempt, status.maxAttempts)"))
        assertFalse(dn.contains("\"Reconnecting (${'$'}{status.attempt}"))
        assertFalse(settingsPage().contains("\"取消授权\""))
    }
}
