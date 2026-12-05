package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.components.ui.SettingsHighlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The settings search finds rows inside pages and lands on them. */
class SettingsRowSearchTest {

    @Test
    fun `row entries point at their page and name the row to light up`() {
        val pages = settingsSearchIndex(developerMode = true).associateBy { it.route }
        val rows = settingsRowEntries(developerMode = true)
        assertTrue("the index should hold rows", rows.size > 50)
        rows.forEach { row ->
            val page = pages[row.route]
            assertTrue("${row.route} is a searchable page", page != null)
            assertEquals(page!!.titleRes, row.groupRes)
            assertEquals(row.titleRes, row.highlightRes)
            assertTrue(row.titleRes != page.titleRes)
        }
        // A known switch on Chat display.
        assertTrue(rows.any { it.route == Screen.SettingPreferencesUI })
    }

    @Test
    fun `developer pages keep their rows out of the normal search`() {
        val normal = settingsRowEntries(developerMode = false).map { it.route }.toSet()
        assertFalse(Screen.Log in normal && settingsSearchIndex(false).none { it.route == Screen.Log })
    }

    @Test
    fun `a highlight request is claimed once, by the row it names, while fresh`() {
        SettingsHighlight.request("Blur effect", nowMs = 1_000L)
        assertFalse(SettingsHighlight.claim("Font size", nowMs = 1_100L))
        assertTrue(SettingsHighlight.claim("blur effect", nowMs = 1_200L))
        assertFalse("claimed already", SettingsHighlight.claim("Blur effect", nowMs = 1_300L))

        SettingsHighlight.request("Blur effect", nowMs = 1_000L)
        assertFalse("stale", SettingsHighlight.claim("Blur effect", nowMs = 1_000L + SettingsHighlight.VALID_MS + 1))
        assertEquals(null, SettingsHighlight.pending.value)
        assertTrue(R.string.settings != 0)
    }
}
