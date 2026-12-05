package me.rerere.rikkahub.ui.pages.setting

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the learned-suggestions wiring on the Tool approvals page. */
class ApprovalSuggestionsWiringTest {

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
    fun `approvals page computes suggestions and applies them through the existing grant`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingToolApprovalsPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("suggestionsFor(statsState, granted, System.currentTimeMillis())"))
        // Applying a suggestion must go through the SAME always-allow set as the chat
        // prompt - revocable from this very page - never a private grant path.
        assertTrue(page.contains("prefs.grantAlways(entry.tool)"))
        assertTrue(page.contains("stats.clear(entry.tool)"))
        assertTrue(page.contains("stats.dismiss(entry.tool)"))
        assertTrue(page.contains("R.string.setting_page_tool_approvals_suggestions_header"))
    }

    @Test
    fun `suggestions never auto-apply`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingToolApprovalsPage.kt").readText().replace("\r\n", "\n")
        // The only grantAlways call on this page must sit inside the suggestion's
        // explicit button handler, not in any LaunchedEffect / init path.
        assertTrue(!page.contains("LaunchedEffect") || !page.contains("grantAlways"))
    }
}
