package me.rerere.rikkahub.data.ai.research

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M48 - dates end-to-end: locale recency, date parsing, date-aware ranking. */
class ResearchDatesTest {

    private fun engine() = DeepResearchEngine(
        { _, _, _, _ -> null },
        { _, _, _ -> emptyList() },
        { it },
        DeepResearchEngine.DEFAULT_TOTAL_BUDGET_MS,
        null,
        DeepResearchEngine.MIN_GAP_BUDGET_MS,
        DeepResearchEngine.MIN_FINAL_SYNTH_BUDGET_MS,
    )

    private fun source(url: String, published: String? = null) =
        ResearchSource(
            id = url.takeLast(6),
            title = url,
            url = url,
            domain = url.substringAfter("://").substringBefore('/'),
            publishedDate = published,
        )

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `inferRecency understands zh ja ru phrases`() {
        assertEquals("day", inferRecency("今天上海的天气"))
        assertEquals("week", inferRecency("最新的 AI 新闻"))
        assertEquals("month", inferRecency("这个月的发布"))
        assertEquals("day", inferRecency("今日のニュース"))
        assertEquals("week", inferRecency("最新のリリース"))
        assertEquals("year", inferRecency("в этом году"))
        assertEquals("week", inferRecency("последние новости"))
        assertEquals("day", inferRecency("сегодня что случилось"))
        assertNull(inferRecency("сколько будет 2 плюс 2"))
        // English still works.
        assertEquals("week", inferRecency("latest news about kotlin"))
    }

    @Test
    fun `a Chinese question about recent work in a field gets no one-week filter`() {
        assertNull(inferRecency("最近电池技术有哪些进展"))
        assertNull(inferRecency("近期的高血压治疗指南"))
        assertEquals("week", inferRecency("本周的人工智能新闻"))
        assertEquals("week", inferRecency("最新的 AI 新闻"))
    }

    @Test
    fun `a Japanese question about recent work in a field gets no one-week filter`() {
        assertNull(inferRecency("最近の電池技術の進歩"))
        assertNull(inferRecency("近期の研究動向"))
        assertEquals("week", inferRecency("今週のAIニュース"))
        assertEquals("week", inferRecency("最新のリリース"))
    }

    @Test
    fun `a Russian question about fresh views or old news gets no one-week filter`() {
        assertNull(inferRecency("свежий взгляд на историю Рима"))
        assertNull(inferRecency("новости о финансовом кризисе 2008 года"))
        assertNull(inferRecency("достижения медицины последних лет"))
        assertEquals("the month phrase now wins", "month", inferRecency("что изменилось за последний месяц"))
        assertEquals("week", inferRecency("что произошло на этой неделе"))
        assertEquals("week", inferRecency("последние новости о Kotlin"))
    }

    @Test
    fun `published date parsing tolerates the common shapes`() {
        assertTrue(publishedDateEpochMs("2026-10-01T12:00:00Z")!! > 0)
        assertTrue(publishedDateEpochMs("2026-10-01T12:00:00+04:00")!! > 0)
        assertTrue(publishedDateEpochMs("2026-10-01")!! > 0)
        assertTrue(publishedDateEpochMs("Thu, 01 Oct 2026 12:00:00 GMT")!! > 0)
        assertNull(publishedDateEpochMs("last Tuesday"))
        assertNull(publishedDateEpochMs(null))
    }

    @Test
    fun `newer dated sources rank above older dated ones`() {
        val ranked = engine().rankSources(
            listOf(
                source("https://a.com/old", published = "2019-01-01"),
                source("https://b.com/undated"),
                source("https://c.com/new", published = "2026-10-01T00:00:00Z"),
                source("https://d.com/mid", published = "2024-05-01"),
            ),
        )
        val order = ranked.map { it.url }
        // Dated beat undated; among dated: newest first.
        assertEquals(
            listOf("https://c.com/new", "https://d.com/mid", "https://a.com/old"),
            order.filter { it != "https://b.com/undated" },
        )
        assertEquals("https://b.com/undated", order.last())
    }

    @Test
    fun `per-sub-question recency and page-date backfill are wired`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/research/DeepResearchEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("recency ?: inferRecency(sub)"))
        assertTrue(src.contains("publishedDate = page.publishedDate"))

        val extractor = repoFile("search/src/main/java/me/rerere/search/extract/WebExtractor.kt").readText().replace("\r\n", "\n")
        assertTrue(extractor.contains("publishedDate = readPublishedDate(doc)"))

        val searx = repoFile("search/src/main/java/me/rerere/search/SearXNGService.kt").readText().replace("\r\n", "\n")
        assertTrue(searx.contains("publishedDate = result.publishedDate"))
    }
}
