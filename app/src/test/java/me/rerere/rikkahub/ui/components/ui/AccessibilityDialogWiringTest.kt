package me.rerere.rikkahub.ui.components.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-10 program Phase 3 - the accessibility dead-end toasts became actionable:
 * a shared dialog routes into the in-app setup page from both failure surfaces.
 */
class AccessibilityDialogWiringTest {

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
    fun `dialog exists and routes to the in-app setup page`() {
        val dialog = read("app/src/main/java/me/rerere/rikkahub/ui/components/ui/AccessibilityRequiredDialog.kt")
        assertTrue(dialog.contains("AlertDialog"))
        assertTrue(dialog.contains("R.string.accessibility_required_title"))

        val route = read("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(route.contains("AccessibilityRequiredDialog("))
        assertTrue(route.contains("result.failure == \"service_off\""))
        assertTrue(route.contains("navStack?.add(Screen.SettingAccessibility)"))

        val screen = read("app/src/main/java/me/rerere/rikkahub/workflow/ui/WorkflowsScreen.kt")
        assertTrue(screen.contains("showA11yDialog = true"))
        assertTrue(screen.contains("AccessibilityRequiredDialog("))
        assertTrue(screen.contains("nav.navigate(Screen.SettingAccessibility)"))

        val page = read("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingAccessibilityPage.kt")
        assertTrue(page.contains("setting_page_accessibility_used_by"))
    }

    @Test
    fun `strings exist in both locales`() {
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf("accessibility_required_title", "accessibility_required_body", "setting_page_accessibility_used_by")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
