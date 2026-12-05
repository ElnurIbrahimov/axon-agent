package me.rerere.rikkahub.data.preferences

import java.io.File
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.3.2 - screen-read "Always Allow" is scoped to the app on screen and
 * time-boxed, instead of a blanket tool grant. These tests cover the pure encoding/expiry
 * rules and pin the wiring (per-call check + grant path) because the DataStore itself is
 * Android-bound.
 */
class ScreenPackageGrantTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `screen grants are per-package and expire`() {
        val now = 1_000L
        val stored = setOf(
            encodeScreenGrant("com.example.chat", now + SCREEN_GRANT_TTL_MS),
            encodeScreenGrant("com.example.bank", now - 1),
        )
        assertEquals(setOf("com.example.chat"), activeScreenPackages(stored, now))
        assertTrue("an expired grant never resurfaces", activeScreenPackages(stored, now + SCREEN_GRANT_TTL_MS + 1).isEmpty())
    }

    @Test
    fun `malformed grants fail closed`() {
        val now = 5L
        assertTrue(
            activeScreenPackages(
                setOf("no-separator", "|123", "pkg|", "pkg|not-a-number", "[Ljava.lang.String;@1"),
                now,
            ).isEmpty(),
        )
        assertEquals(setOf("pkg"), activeScreenPackages(setOf("pkg|${now + 1}"), now))
    }

    @Test
    fun `the scoped tools are exactly the screen read tools`() {
        assertEquals(
            setOf("take_screenshot", "read_window_tree", "find_node"),
            ToolApprovalDefaults.SCOPED_SCREEN_TOOLS,
        )
        ToolApprovalDefaults.SCOPED_SCREEN_TOOLS.forEach { tool ->
            assertTrue("$tool must still require approval", tool in ToolApprovalDefaults.ALWAYS_ASK)
            assertTrue("$tool keeps the Always Allow button (scoped meaning)", ToolApprovalDefaults.allowsAlwaysAllow(tool))
            assertTrue(ToolApprovalDefaults.isScopedScreenTool(tool))
        }
        assertFalse(ToolApprovalDefaults.isScopedScreenTool("tap"))
    }

    @Test
    fun `auto approval requires the foreground package to hold a live grant`() {
        val now = 10_000L
        val chat = "com.example.chat"
        val bank = "com.example.bank"
        val grants = activeScreenPackages(setOf(encodeScreenGrant(chat, now + 60_000)), now)

        assertTrue("the granted app on screen is auto-approved", grants.contains(chat))
        assertFalse("another app on screen is not", grants.contains(bank))
        assertFalse(
            "an expired grant does not auto-approve",
            activeScreenPackages(setOf(encodeScreenGrant(chat, now - 1)), now).contains(chat),
        )
    }

    @Test
    fun `the in-app approval card names the app a screen grant applies to`() {
        // Audit 2026-10-18 P0.3.3 - the user must see which app "Always allow" binds to.
        val ui = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageTools.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(ui.contains("isScopedScreenTool(tool.toolName)"))
        assertTrue(ui.contains("currentForegroundPackage()"))
        assertTrue(ui.contains("chat_message_tool_screen_scope"))
        val en = repoFile("app/src/main/res/values/strings.xml").readText().replace("\r\n", "\n")
        val zh = repoFile("app/src/main/res/values-zh/strings.xml").readText().replace("\r\n", "\n")
        listOf(
            "chat_message_tool_screen_scope",
            "chat_message_tool_screen_scope_unknown",
        ).forEach { key ->
            assertTrue("en strings missing $key", en.contains("name=\"$key\""))
            assertTrue("zh strings missing $key", zh.contains("name=\"$key\""))
        }
    }

    @Test
    fun `the always-allow write path is scoped before the global grant`() {
        val controller = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/chat/ChatApprovalController.kt",
        ).readText().replace("\r\n", "\n")
        val grantFunction = controller
            .substringAfter("private suspend fun grantAlwaysScope")
            .substringBefore("private suspend fun rerunTool")
        val scopedIndex = grantFunction.indexOf("isScopedScreenTool(toolName)")
        val globalIndex = grantFunction.indexOf("grantAlways(toolName)")
        assertTrue("the scoped branch exists", scopedIndex >= 0)
        assertTrue("the global grant is only reached after the scoped branch", globalIndex > scopedIndex)
        assertTrue("the scoped branch writes a per-package grant", grantFunction.contains("grantScreenPackage("))
        assertTrue("no foreground package -> chat-scoped fallback", grantFunction.contains("grantForChat(conversationId, toolName)"))

        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatToolAutoApproval.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("isScopedScreenTool(toolName)"))
        assertTrue(service.contains("currentScreenPackageGrants()"))
        assertTrue(service.contains("currentForegroundPackage()"))
    }
}
