package me.rerere.rikkahub

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free-search follow-up - wiring pins: the app startup must run the one-time free-stack
 * migration, and the flag must round-trip through the preferences store.
 */
class SearchStackWiringTest {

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
    fun `app startup introduces the free search stack once`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("introduceFreeSearchStack()"))
        assertTrue(app.contains("withFreeSearchStack(s.searchServices)"))
        assertTrue(app.contains("searchStackIntroduced"))
    }

    @Test
    fun `the one-time flag round-trips through the preferences store`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("val SEARCH_STACK_INTRODUCED = "))
        assertTrue(src.contains("preferences[SEARCH_STACK_INTRODUCED] = settings.searchStackIntroduced"))
        val uses = Regex(Regex.escape("preferences[SEARCH_STACK_INTRODUCED]")).findAll(src).count()
        assertTrue("flag loaded (uses=$uses)", uses >= 2)
    }

    @Test
    fun `search settings reorder compensates for the caption offset`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "reorder must subtract the caption item offset (ten-lens-2026-10-11 L3-01)",
            src.contains("val fromIndex = from.index - 1") && src.contains("val toIndex = to.index - 1"),
        )
    }

    @Test
    fun `adding a provider keeps the primary bound to its engine`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "prepending a provider must shift searchServiceSelected (ten-lens-2026-10-11 L3-02)",
            src.contains("searchServiceSelected = (latest.searchServiceSelected + 1)"),
        )
    }
}
