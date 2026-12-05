package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Wiring pins for opt-in smart routing: pref round-trip, the completion-path intercept, the toggle. */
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
    fun `preference round-trips`() {
        val prefs = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(prefs.contains("val SMART_ROUTING_ENABLED = booleanPreferencesKey(\"smart_routing_enabled\")"))
        assertTrue(prefs.contains("preferences[SMART_ROUTING_ENABLED] = settings.smartRoutingEnabled"))
        assertTrue(prefs.contains("smartRoutingEnabled = preferences[SMART_ROUTING_ENABLED] == true,"))
    }

    @Test
    fun `completion path intercepts the model resolution`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        // Room members keep their own model: smart routing never moves them.
        assertTrue(service.contains("if (!settings.smartRoutingEnabled || isRoomMember) return@runCatching null"))
        assertTrue(service.contains("SmartRouting.routeToFastModel("))
        assertTrue(service.contains("val primaryModelId = routedOverrideId"))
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
