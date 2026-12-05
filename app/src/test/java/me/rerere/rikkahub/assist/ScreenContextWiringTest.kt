package me.rerere.rikkahub.assist

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 5.2 - screen-context wiring: the quick action captures via the accessibility
 * service and stages text + screenshot through the share flow; the shortcut exposes it.
 */
class ScreenContextWiringTest {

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

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `capture reuses the service primitives`() {
        val capture = read("app/src/main/java/me/rerere/rikkahub/assist/ScreenContextCapture.kt")
        assertTrue(capture.contains("svc.traverseTree("))
        assertTrue(capture.contains("svc.captureScreenshot(0)"))
        assertTrue(capture.contains("RikkaAccessibilityService.instance"))
        assertTrue(capture.contains("MAX_TEXT_CHARS"))
    }

    @Test
    fun `the action captures and stages through the share flow`() {
        val route = read("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(route.contains("me.rerere.rikkahub.action.SCREEN_CONTEXT"))
        assertTrue(route.contains("ScreenContextCapture.capture()"))
        assertTrue(route.contains("createChatFilesByByteArrays("))
        assertTrue(route.contains("Screen.ShareHandler("))
        val shortcuts = read("app/src/main/res/xml/shortcuts.xml")
        assertTrue(shortcuts.contains("me.rerere.rikkahub.action.SCREEN_CONTEXT"))
        assertTrue(shortcuts.contains("@drawable/ic_lucide_scan"))
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf("screen_context_unavailable", "shortcut_screen_context")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
