package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which pages a standard run reads: a page passed over once stays readable, the screen's own picks
 * beat the per-site cap, and the screen is shown the most relevant results, not the most trusted.
 */
class ResearchSelectionTest {

    private val settings = Settings()

    private val page = (1..30).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found."

    private val goodFacts =
        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""

    private fun source(id: String, url: String, title: String) =
        ResearchSource(id = id, title = title, url = url, domain = url.substringAfter("://").substringBefore('/'))

    @Test
    fun `a page the screen passed over is read when the answer check finds it again`() = runBlocking {
        val skipped = source("cc33cc", "https://records.example/prices", "Official price records")
        val roundOne = listOf(
            source("aa11aa", "https://a.example/survey", "Battery survey"),
            source("bb11bb", "https://b.example/blog", "Battery blog"),
            source("dd11dd", "https://d.example/news", "Battery news"),
            skipped,
        )
        var checks = 0
        val read = mutableListOf<String>()
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("choosing which web search results to read") -> "[1, 2, 3]"
                    prompt.contains("extracting evidence") -> goodFacts
                    prompt.contains("checking a research answer") -> if (checks++ == 0) {
                        """{"conditions":[{"text":"the pack price in 2024","verdict":"not_met","facts":["F1"]}],""" +
                            """"alternative":"","searches":["battery pack price 2024 official records"]}"""
                    } else {
                        null
                    }
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ -> if (query.contains("records")) listOf(skipped) else roundOne },
            read = { read += it.id; it.copy(text = page) },
            minAnswerCheckBudgetMs = 0,
        ).run(settings, "battery pack price per kWh in 2024", maxSources = 3)

        assertTrue("round one passed over the records page", read.indexOf("cc33cc") >= 3)
        assertTrue(read.toString(), result.sources.any { it.id == "cc33cc" && it.wasRead() })
    }

    @Test
    fun `the screen's picks are read even when they share one site`() = runBlocking {
        val candidates = listOf(
            source("w1", "https://en.wikipedia.org/wiki/One", "Player one"),
            source("w2", "https://en.wikipedia.org/wiki/Two", "Player two"),
            source("w3", "https://en.wikipedia.org/wiki/Three", "Player three"),
            source("o1", "https://one.example/a", "Other one"),
            source("o2", "https://two.example/b", "Other two"),
        )
        val read = mutableListOf<String>()
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["players final teams"]"""
                    prompt.contains("choosing which web search results to read") -> "[1, 2, 3]"
                    prompt.contains("cited research report") -> "R"
                    prompt.contains("sufficient to answer") -> "NONE"
                    else -> null
                }
            },
            search = { _, _, _ -> candidates },
            read = { read += it.id; it.copy(text = "text of ${it.id}") },
        ).run(settings, "players final teams", maxSources = 3)

        assertEquals(listOf("w1", "w2", "w3"), read.sorted())
    }

    @Test
    fun `the screen is shown the engines' best hits, not only the most trusted sites`() = runBlocking {
        val best = source("best01", "https://smallsite.example/answer", "Best answer page")
        val agencies = (1..49).map { source("g$it", "https://agency$it.gov/page", "Agency page $it") }
        var shown = ""
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["kakapo population"]"""
                    prompt.contains("choosing which web search results to read") -> {
                        shown = prompt
                        "[1]"
                    }
                    prompt.contains("cited research report") -> "R"
                    prompt.contains("sufficient to answer") -> "NONE"
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(best) + agencies },
            read = { it.copy(text = "t") },
        ).run(settings, "kakapo population", maxSources = 3)

        assertTrue(shown.take(400), shown.contains("1. Best answer page"))
    }

    @Test
    fun `pinned picks keep their seats and count toward their site's cap`() {
        val engine = DeepResearchEngine(complete = { _, _, _, _ -> null }, search = { _, _, _ -> emptyList() }, read = { it })
        val wiki = (1..3).map { source("w$it", "https://en.wikipedia.org/wiki/$it", "Wiki $it") }
        val ranked = wiki + listOf(source("w4", "https://en.wikipedia.org/wiki/4", "Wiki 4"), source("o1", "https://o.example/1", "Other"))

        val picked = engine.selectDiverseSources(ranked, maxSources = 4, pinned = wiki).map { it.id }

        assertEquals(listOf("w1", "w2", "w3", "o1"), picked)
    }
}
