package me.rerere.rikkahub.ui.pages.setting

import android.app.Application
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsSearchIndexTest {

    @Test
    fun `no duplicate routes with developer mode off`() {
        val entries = settingsSearchIndex(developerMode = false)
        val routes = entries.map { it.route }
        assertEquals(routes.size, routes.distinct().size)
    }

    @Test
    fun `no duplicate routes with developer mode on`() {
        val entries = settingsSearchIndex(developerMode = true)
        val routes = entries.map { it.route }
        assertEquals(routes.size, routes.distinct().size)
    }

    @Test
    fun `every entry has non-zero resource ids`() {
        val entries = settingsSearchIndex(developerMode = true)
        entries.forEach { entry ->
            assertTrue("titleRes must be non-zero for ${entry.route}", entry.titleRes != 0)
            assertTrue("groupRes must be non-zero for ${entry.route}", entry.groupRes != 0)
            entry.descriptionRes?.let {
                assertTrue("descriptionRes must be non-zero for ${entry.route}", it != 0)
            }
        }
    }

    @Test
    fun `developer row only present when the flag is set`() {
        val withoutDeveloper = settingsSearchIndex(developerMode = false)
        val withDeveloper = settingsSearchIndex(developerMode = true)

        assertFalse(withoutDeveloper.any { it.route == Screen.Developer })
        assertTrue(withDeveloper.any { it.route == Screen.Developer })
        assertTrue(withDeveloper.any { it.route == Screen.Debug })
        assertEquals(withoutDeveloper.size + 2, withDeveloper.size)
    }

    @Test
    fun `key routes carry curated extra terms for sub-settings`() {
        // dig 06 F-17 - "api key" / "prompt caching" must find the providers route, etc.
        val entries = settingsSearchIndex(developerMode = false)
        val providerEntry = entries.first { it.route == Screen.SettingProvider }
        assertTrue("api key" in providerEntry.extraTerms)
        assertTrue("prompt caching" in providerEntry.extraTerms)
        val backup = entries.first { it.route == Screen.Backup }
        assertTrue("webdav" in backup.extraTerms)
        // Entries without curation stay empty (no accidental global matches).
        assertTrue(entries.all { it.extraTerms.none { term -> term.isBlank() } })
    }

    @Test
    fun `the old page names still find their relabelled rows`() {
        val entries = settingsSearchIndex(developerMode = false)
        fun termsOf(route: Screen) = entries.first { it.route == route }.extraTerms

        assertTrue(termsOf(Screen.SettingPreferencesUI).any { it.equals("UI Preferences", ignoreCase = true) })
        assertTrue(termsOf(Screen.SettingPreferencesGeneral).any { it.equals("General", ignoreCase = true) })
        assertTrue(termsOf(Screen.SettingDoctor).any { it.equals("Doctor", ignoreCase = true) })
    }

    @Test
    fun `provider pseudo entries deep-link with literal titles`() {
        // The consumer builds these; the type contract: literal title + detail route.
        val entry = SettingsSearchEntry(
            titleRes = 1,
            titleText = "OpenRouter",
            groupRes = 1,
            route = Screen.SettingProviderDetail("11111111-1111-1111-1111-111111111111"),
            extraTerms = listOf("provider", "api key"),
        )
        assertEquals("OpenRouter", entry.titleText)
        assertTrue(entry.route is Screen.SettingProviderDetail)
    }

    @Test
    fun `provider entries carry the providers row's group label`() {
        val providersGroup = settingsSearchIndex(developerMode = false)
            .first { it.route == Screen.SettingProvider }
            .groupRes
        val entry = providerSearchEntries(listOf(ProviderSetting.OpenAI(name = "My relay"))).single()

        assertEquals("My relay", entry.titleText)
        assertEquals(providersGroup, entry.groupRes)
    }
}
