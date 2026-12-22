package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring pins for opt-in smart routing: the toggle. The preference round-trip is a behaviour test
 * now (SettingsRoundTripTest), and so is where a turn goes (TurnModelScenarioTest).
 */
class SmartRoutingWiringTest {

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
    fun `settings page exposes the toggle in both locales`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingModelPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("SmartRoutingSettingItem(settings = settings, vm = vm)"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf("setting_model_page_smart_routing", "setting_model_page_smart_routing_desc")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
