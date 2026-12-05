package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.search.extract.ExtractMode
import me.rerere.search.extract.WebExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** R6 - research follows the links inside pages it already read. */
class ResearchLinksTest {

    private val settings = Settings()

    @Test
    fun `the article body's links come back with the text`() {
        val html = """
            <html><body><nav><a href="/home">Home page of the site</a></nav>
            <article><p>The 1066 battle is described in ${"long text ".repeat(30)}
            <a href="/wiki/Battle_of_Hastings">Battle of Hastings</a> and
            <a href="https://other.example/report#top">the full report</a>
            <a href="#cite_note-1">[1]</a>
            <a href="mailto:a@b.example">mail us</a></p></article></body></html>
        """.trimIndent()
        val page = WebExtractor.extract(html, "https://en.example/wiki/1066", ExtractMode.ARTICLE, 10_000, withLinks = true)
        val urls = page.links.map { it.href }
        assertTrue(urls.toString(), "https://en.example/wiki/Battle_of_Hastings" in urls)
        assertTrue(urls.toString(), "https://other.example/report#top" in urls)
        assertFalse("navigation is not the article", urls.any { it.endsWith("/home") })
        assertFalse("a link to the page itself is dropped", urls.any { it.contains("cite_note") })
        assertFalse(urls.any { it.startsWith("mailto:") })
        assertTrue(WebExtractor.extract(html, "https://en.example/wiki/1066", ExtractMode.ARTICLE, 10_000).links.isEmpty())
    }

    @Test
    fun `only links that can lead to a content page are followable`() {
        assertTrue(isFollowableLink(PageLink("https://en.example/wiki/Battle_of_Hastings", "Battle of Hastings")))
        assertFalse(isFollowableLink(PageLink("https://en.example/wiki/File:Map.png", "Map of the battle")))
        assertFalse(isFollowableLink(PageLink("https://en.example/wiki/Special:Random", "Random article")))
        assertFalse(isFollowableLink(PageLink("https://x.example/photo.JPG", "A photo of it")))
        assertFalse(isFollowableLink(PageLink("https://x.example/share/123", "Share this story")))
        assertFalse(isFollowableLink(PageLink("https://x.example/a", "[1]")))
        assertFalse(isFollowableLink(PageLink("ftp://x.example/a", "Battle archive")))
    }

    private fun read(id: String, url: String, vararg links: PageLink) = ResearchSource(
        id = id, title = id, url = url, domain = url.substringAfter("://").substringBefore('/'),
        text = "page $id", links = links.toList(),
    )

    @Test
    fun `the offered links are the related ones, never a page already taken`() {
        val pages = listOf(
            read(
                "a", "https://a.example/1",
                PageLink("https://a.example/1#x", "Battle of Hastings again"),
                PageLink("https://b.example/hastings", "Battle of Hastings aftermath"),
                PageLink("https://c.example/recipes", "Seasonal soup recipes"),
                PageLink("https://d.example/taken", "Hastings castle history"),
            ),
            read("b", "https://e.example/2", PageLink("https://b.example/hastings", "Hastings 1066 battle")),
            read("c", "https://f.example/3", PageLink("https://g.example/hastings", "Battle of Hastings")).copy(readError = "timeout"),
        )
        val offered = linkCandidates(pages, "Who won the battle of Hastings", taken = { it.contains("d.example") })
        assertEquals(listOf("https://b.example/hastings"), offered.map { it.url })
        assertTrue(linkCandidates(pages, "battle of Hastings", { false }, blockedDomains = listOf("b.example")).none { it.url.contains("b.example") })
    }

    @Test
    fun `a reply picks links by number, as JSON or as LINK lines`() {
        assertEquals(listOf(1, 2), parseLinkPicks("""{"searches":[],"links":["L2", 3, "L9"]}""", 4))
        assertEquals(listOf(0), parseLinkPicks("lfp cycle life\nLINK L1\n", 2))
        assertEquals(listOf(0, 1, 2), parseLinkPicks("""{"links":["L1","L2","L3","L4"]}""", 5))
        assertEquals(emptyList<Int>(), parseLinkPicks("NONE", 3))
        val engine = DeepResearchEngine(complete = { _, _, _, _ -> null }, search = { _, _, _ -> emptyList() }, read = { it })
        assertEquals(listOf("lfp cycle life"), engine.parseGapQueries("lfp cycle life\nLINK L1"))
    }

    @Test
    fun `a worker step is done, or names new searches and links`() {
        assertTrue(parseWorkerStep("""{"done":true}""", 3).done)
        assertTrue(parseWorkerStep(null, 3).done)
        assertTrue(parseWorkerStep("""{"missing":"x","searches":[],"links":[]}""", 3).done)
        val step = parseWorkerStep("""{"missing":"the 2023 value","searches":["item 3 value 2023","a","b c d","x y z"],"links":["L2"]}""", 3)
        assertFalse(step.done)
        assertEquals(listOf("item 3 value 2023", "b c d"), step.queries)
        assertEquals(listOf(1), step.links)
    }

    @Test
    fun `the gap step can open a link from a page already read`() = runBlocking {
        val reads = Collections.synchronizedList(mutableListOf<String>())
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        val page = "The pack price fell to 152 dollars per kWh in 2024, the survey found. " + "Filler text. ".repeat(40)
        val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")
        val facts = """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> facts
                    prompt.contains("key claims that answer") ->
                        """{"claims":[{"text":"Pack prices fell to 152 USD/kWh in 2024","importance":3,"support":["F1"]}]}"""
                    prompt.contains("weakly supported claims") -> """{"searches":[],"links":["L1"]}"""
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(found) },
            read = { source ->
                reads += source.url
                if (source.url == found.url) {
                    source.copy(
                        text = page,
                        links = listOf(
                            PageLink("https://b.example/pack-price-report", "Battery pack price survey full report"),
                            PageLink("https://c.example/garden", "Garden furniture sale"),
                        ),
                    )
                } else {
                    source.copy(text = page)
                }
            },
        ).run(settings, "battery pack price per kWh")

        val gap = prompts.first { it.contains("weakly supported claims") }
        assertTrue(gap, gap.contains("L1. \"Battery pack price survey full report\" b.example/pack-price-report"))
        assertFalse(gap, gap.contains("Garden furniture"))
        assertTrue(reads.toString(), "https://b.example/pack-price-report" in reads)
    }

    @Test
    fun `a team worker takes its own follow-up step and opens a link it found`() = runBlocking {
        val reads = Collections.synchronizedList(mutableListOf<String>())
        val steps = AtomicInteger(0)
        val next = AtomicInteger(0)
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("leading a research team") ->
                        """[{"area":"Area one","kind":"general","queries":["area one search"]},{"area":"Area two","kind":"general","queries":["area two search"]}]"""
                    prompt.contains("one researcher on a team") ->
                        if (steps.incrementAndGet() <= 2) """{"missing":"details","searches":[],"links":["L1"]}""" else """{"done":true}"""
                    prompt.contains("extracting evidence") -> {
                        val item = Regex("""value for item (\d+)""").find(prompt)?.groupValues?.get(1)
                        if (item == null) """{"facts":[]}"""
                        else """{"facts":[{"passage":"P1","quote":"value for item $item was","fact":"Item $item has a value."}]}"""
                    }
                    prompt.contains("sufficient to answer") -> "NONE"
                    prompt.contains("from checked evidence") -> "## Answer\nItem 1 has a value [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ ->
                (1..3).map {
                    val n = next.incrementAndGet()
                    ResearchSource(id = "p%05d".format(n), title = "Page $n for $query", url = "https://site$n.example/p", domain = "site$n.example")
                }
            },
            read = { source ->
                reads += source.url
                val n = reads.size + 100
                source.copy(
                    text = "The value for item $n was recorded in 2024.",
                    links = listOf(PageLink("https://deep$n.example/details", "Area one and area two detailed record")),
                )
            },
            minGapBudgetMs = 0,
            minFactPathBudgetMs = 0,
        ).run(settings, "How do the areas compare?", maxSources = 40, workers = 2)

        assertTrue("worker steps asked: ${steps.get()}", steps.get() >= 2)
        assertTrue(reads.toString(), reads.any { it.contains("deep") && it.endsWith("/details") })
        assertTrue(result.sources.any { it.url.contains("/details") })
    }
}
