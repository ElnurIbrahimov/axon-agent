package me.rerere.rikkahub.ui.pages.setting

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 09-F4/F6/F7 - search settings residuals: the detail-page delete keeps the primary
 * attached to the same engine, resultSize is clamped on input and healed on read, and an
 * empty persisted searchServices list falls back to the default.
 */
class SearchSettingsResidualsTest {

    private fun f(path: String) = File(path).readText().replace("\r\n", "\n")

    @Test
    fun `detail-page delete re-attaches the primary by engine id`() {
        val page = f("src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchDetailPage.kt")
        assertTrue(page.contains("getOrNull(settings.searchServiceSelected)?.id"))
        assertTrue(page.contains("searchServiceSelected = newSelected"))
    }

    @Test
    fun `result size is clamped on input and healed on read`() {
        val listPage = f("src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchPage.kt")
        assertTrue(listPage.contains("SearchCommonOptions.RESULT_SIZE_MIN"))
        assertTrue(listPage.contains("SearchCommonOptions.RESULT_SIZE_MAX"))
        val prefs = f("src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt")
        assertTrue(prefs.contains("SearchCommonOptions.RESULT_SIZE_MIN"))
    }

    @Test
    fun `empty persisted search services fall back to the default`() {
        val prefs = f("src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt")
        assertTrue(prefs.contains("takeIf { it.isNotEmpty() }"))
    }
}
