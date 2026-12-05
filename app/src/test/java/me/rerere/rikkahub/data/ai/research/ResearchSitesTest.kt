package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import me.rerere.rikkahub.data.ai.tools.siteList
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** R9 - a research run can be limited to some sites. */
class ResearchSitesTest {

    @Test
    fun `sites are cleaned to bare hosts`() {
        assertEquals(
            listOf("nature.com", "arxiv.org"),
            normalizeSites(listOf("https://www.nature.com/articles/x", "arxiv.org", "NATURE.com", "not a site", "a b.com"), 5),
        )
        assertEquals(2, normalizeSites(listOf("a.com", "b.com", "c.com"), 2).size)
        assertEquals(listOf("a.com", "b.com"), siteList(buildJsonArray { add("a.com"); add("b.com") }))
        assertEquals(listOf("a.com", "b.com"), siteList(JsonPrimitive("a.com, b.com")).filter { it.isNotBlank() })
    }

    @Test
    fun `a query asks the engines for the sites, and only their pages pass`() {
        assertEquals("pack price", siteRestricted("pack price", emptyList()))
        assertEquals("pack price site:a.com", siteRestricted("pack price", listOf("a.com")))
        assertEquals("pack price (site:a.com OR site:b.org)", siteRestricted("pack price", listOf("a.com", "b.org")))
        assertTrue(onSites("news.a.com", listOf("a.com")))
        assertFalse(onSites("a.com.evil.example", listOf("a.com")))
        assertTrue(onSites("anything.example", emptyList()))
    }

    @Test
    fun `a limited run searches and reads only the named sites`() = runBlocking {
        val queries = Collections.synchronizedList(mutableListOf<String>())
        val reads = Collections.synchronizedList(mutableListOf<String>())
        val result = withContext(ResearchSites(listOf("a.example"))) {
            DeepResearchEngine(
                complete = { _, prompt, _, _ ->
                    when {
                        prompt.contains("planning web research") -> """["battery pack price"]"""
                        else -> null
                    }
                },
                search = { _, query, _ ->
                    queries += query
                    listOf(
                        ResearchSource(id = "aa11aa", title = "On site", url = "https://a.example/survey", domain = "a.example"),
                        ResearchSource(id = "bb22bb", title = "Off site", url = "https://b.example/survey", domain = "b.example"),
                    )
                },
                read = { reads += it.url; it.copy(text = "The pack price fell to 152 dollars per kWh in 2024.") },
            ).run(Settings(), "battery pack price per kWh")
        }
        assertTrue(queries.toString(), queries.isNotEmpty() && queries.all { it.endsWith(" site:a.example") })
        assertEquals(listOf("https://a.example/survey"), reads.distinct())
        assertTrue(result.sources.none { it.domain == "b.example" })
    }
}
