package me.rerere.rikkahub.data.preferences

import java.io.File
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.ai.tools.ScreenReadGrants
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.service.chat.screenGrantPackage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /**
     * T9: the owner taps "Always" inside Axon, so the screen at tap time is Axon itself. The card
     * and the grant both name the app stamped on the call when it asked; Axon itself, or no stamp,
     * means this chat only.
     */
    @Test
    fun `T9, the card and the grant name the app stamped when the read asked`() {
        fun read(stamped: String?) = UIMessagePart.Tool(toolCallId = "r1", toolName = "read_window_tree", input = "{}").also { tool ->
            if (stamped != null) {
                tool.metadata = buildJsonObject { put(ApprovalPoint.METADATA_KEY, ApprovalPoint(null, stamped, 540, 1200, 56).toJson()) }
            }
        }
        assertEquals("com.example.chat", screenGrantPackage(read("com.example.chat"), "excp.rikkahub"))
        assertNull("Axon itself was in front: this chat only", screenGrantPackage(read("excp.rikkahub"), "excp.rikkahub"))
        assertNull("no stamp: this chat only", screenGrantPackage(read(null), "excp.rikkahub"))
    }

    /** T9 review: a screenshot's pixels hold every window (a heads-up code, split screen), so no app grant covers one. */
    @Test
    fun `T9, the app grant never covers a screenshot`() {
        val granted = setOf("com.example.chat")
        assertTrue(ScreenReadGrants.appGrantApproves("read_window_tree", "com.example.chat", granted))
        assertTrue(ScreenReadGrants.appGrantApproves("find_node", "com.example.chat", granted))
        assertFalse(ScreenReadGrants.appGrantApproves("take_screenshot", "com.example.chat", granted))
        assertFalse(ScreenReadGrants.appGrantApproves("read_window_tree", "com.example.bank", granted))
        val shot = UIMessagePart.Tool(toolCallId = "s1", toolName = "take_screenshot", input = "{}").also { tool ->
            tool.metadata = buildJsonObject { put(ApprovalPoint.METADATA_KEY, ApprovalPoint(null, "com.example.chat", 540, 1200, 56).toJson()) }
        }
        assertNull("its Always is a chat grant", screenGrantPackage(shot, "excp.rikkahub"))
    }

    /** T9: a read the app grant alone approved is limited to that app; one approved any other way is not. */
    @Test
    fun `T9, only a read the app grant alone approved is limited to its app`() {
        assertTrue(ScreenReadGrants.approvedByGrant(withGrant = true, withoutGrant = false))
        assertFalse("YOLO or a chat grant approved it anyway", ScreenReadGrants.approvedByGrant(withGrant = true, withoutGrant = true))
        assertFalse(ScreenReadGrants.approvedByGrant(withGrant = false, withoutGrant = false))
        ScreenReadGrants.record("c1", "read_window_tree", "com.example.chat")
        assertEquals("com.example.chat", ScreenReadGrants.of("c1", "read_window_tree"))
        assertNull("another chat", ScreenReadGrants.of("c2", "read_window_tree"))
        ScreenReadGrants.record("c1", "read_window_tree", null)
        assertNull("the next decision replaces it", ScreenReadGrants.of("c1", "read_window_tree"))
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
