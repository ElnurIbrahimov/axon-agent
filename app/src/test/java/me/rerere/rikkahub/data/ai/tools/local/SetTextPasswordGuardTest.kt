package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7.6 - set_text must refuse password fields, mirroring the agent-keyboard's
 * refusal to read them. The execute body needs a live AccessibilityService, so the
 * guard contract is pinned by source scan: the check exists, sits BEFORE the
 * ACTION_SET_TEXT performAction call, and carries the stable refusal code.
 */
class SetTextPasswordGuardTest {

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

    @Test
    fun `password gate runs before ACTION_SET_TEXT`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/FindNodeTool.kt").readText().replace("\r\n", "\n")

        val gate = src.indexOf("if (editable.isPassword || target.isPassword)")
        val action = src.indexOf("AccessibilityNodeInfo.ACTION_SET_TEXT, args)")
        assertTrue("password gate must exist", gate >= 0)
        assertTrue("ACTION_SET_TEXT call must exist", action >= 0)
        assertTrue("gate must run before the action", gate < action)
        assertTrue("refusal code must be stable", src.contains("\"password_field\""))
        assertTrue(
            "refusal must say the user has to type it",
            src.contains("Ask the user to type into it themselves."),
        )
    }

    @Test
    fun `gate lives in the set_text function`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/FindNodeTool.kt").readText().replace("\r\n", "\n")
        // The guard belongs to set_text (the typing path), not click_node (no text input).
        val clickFn = src.indexOf("fun clickNodeTool(")
        val setFn = src.indexOf("fun setTextTool(")
        val gate = src.indexOf("if (editable.isPassword || target.isPassword)")
        assertTrue("set_text follows click_node", setFn > clickFn)
        assertTrue("gate belongs to the set_text body", gate > setFn)
    }
}
