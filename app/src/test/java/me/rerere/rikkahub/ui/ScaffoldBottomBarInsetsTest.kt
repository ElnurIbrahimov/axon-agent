package me.rerere.rikkahub.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device-pass round - the app is edge-to-edge (RouteActivity/BrowserActivity call
 * enableEdgeToEdge), and custom Scaffold bottom bars built from Surface + Row do NOT
 * get navigation-bar insets automatically (only M3 NavigationBar/BottomAppBar do).
 * On a 3-button-nav device the un-padded rows sit UNDER the system buttons: the tap
 * lands on Recents/Home/Back instead of the action. Every custom bottom bar must pad.
 */
class ScaffoldBottomBarInsetsTest {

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
    fun `custom scaffold bottom bars pad the navigation bars`() {
        for (rel in listOf(
            "app/src/main/java/me/rerere/rikkahub/ui/pages/setting/scheduledjobs/ScheduledJobDetailScreen.kt",
            "app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowDetailScreen.kt",
            "app/src/main/java/me/rerere/rikkahub/browser/BrowserAiStripe.kt",
        )) {
            val src = repoFile(rel).readText().replace("\r\n", "\n")
            assertTrue("$rel must pad navigation bars on its custom bottom bar", src.contains(".navigationBarsPadding()"))
        }
    }

    @Test
    fun `chat input keeps both inset consumers`() {
        // The chat composer is the one custom bar that was already correct; keep it so.
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains(".navigationBarsPadding()"))
        assertTrue(src.contains(".imePadding()"))
    }
}
