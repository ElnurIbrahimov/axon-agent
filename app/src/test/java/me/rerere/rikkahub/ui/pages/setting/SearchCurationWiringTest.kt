package me.rerere.rikkahub.ui.pages.setting

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the search curation round: domain rules + engine health, storage and application. */
class SearchCurationWiringTest {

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
    fun `domain rules parse from mixed separators, normalized`() {
        assertEquals(
            listOf("example.com", "spam.net", "blog.example.com"),
            parseDomainRules("Example.com, spam.net\nblog.example.com;example.com"),
        )
        assertEquals(emptyList<String>(), parseDomainRules("  ,  ; "))
    }

    @Test
    fun `engine health age is compact`() {
        val now = 1_000_000_000L
        assertEquals("<1m", engineHealthAgo(now - 10_000, now))
        assertEquals("12m", engineHealthAgo(now - 12 * 60_000, now))
        assertEquals("3h", engineHealthAgo(now - 3 * 60 * 60_000, now))
        assertEquals("-", engineHealthAgo(null, now))
    }

    @Test
    fun `search tool applies the user domain rules`() {
        val tools = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/SearchTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("applyDomainCuration("))
        assertTrue(tools.contains("settings.searchBlockedDomains"))
        assertTrue(tools.contains("settings.searchBoostedDomains"))
    }

    @Test
    fun `research search step filters blocked domains`() {
        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/research/DeepResearchEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("isDomainBlocked(source.domain, settings.searchBlockedDomains)"))
    }

    @Test
    fun `settings persist the domain lists and the search page surfaces them`() {
        val store = repoFile("app/src/main/java/me/rerere/rikkahub/data/datastore/PreferencesStore.kt").readText().replace("\r\n", "\n")
        assertTrue(store.contains("SEARCH_BLOCKED_DOMAINS = stringPreferencesKey(\"search_blocked_domains\")"))
        assertTrue(store.contains("SEARCH_BOOSTED_DOMAINS = stringPreferencesKey(\"search_boosted_domains\")"))
        assertTrue(store.contains("val searchBlockedDomains: List<String> = emptyList()"))
        assertTrue(store.contains("val searchBoostedDomains: List<String> = emptyList()"))

        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingSearchPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("DomainRulesSection("))
        assertTrue(page.contains("EngineHealthSection(services = settings.searchServices)"))
        assertTrue(page.contains("SearchEngineHealth.snapshots"))
    }
}
