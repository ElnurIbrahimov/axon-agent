package me.rerere.search.vertical

import me.rerere.search.SearchResult.SearchResultItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R2.3 - the specialist sources' JSON, trimmed from live answers (2026-11-02). */
class VerticalSearchParsingTest {

    @Test
    fun `openalex prefers the open-access copy and rebuilds the abstract`() {
        val body = """
            {"results":[{"display_name":"Retrieval-Augmented Generation for Knowledge-Intensive NLP Tasks",
              "doi":"https://doi.org/10.48550/arxiv.2005.11401","publication_date":"2020-05-22",
              "open_access":{"oa_url":"https://arxiv.org/pdf/2005.11401"},
              "primary_location":{"landing_page_url":"https://arxiv.org/abs/2005.11401","source":{"display_name":"arXiv"}},
              "abstract_inverted_index":{"Large":[0],"models":[2],"language":[1],"store":[3],"facts.":[4]}},
             {"display_name":"No link at all"}]}
        """.trimIndent()
        val items = parseOpenAlex(body)
        assertEquals(1, items.size)
        assertEquals("https://arxiv.org/pdf/2005.11401", items[0].url)
        assertEquals("arXiv - Large language models store facts.", items[0].text)
        assertEquals("2020-05-22", items[0].publishedDate)
    }

    @Test
    fun `europe pmc links the article page and strips markup from abstracts`() {
        val body = """
            {"resultList":{"result":[{"title":"Intermittent fasting versus continuous calorie restriction","pmid":"36161523",
              "abstractText":"<h4>Background</h4>Weight loss was similar.","journalInfo":{"journal":{"title":"BMJ"}},
              "firstPublicationDate":"2022-09-26"}]}}
        """.trimIndent()
        val item = parseEuropePmc(body).single()
        assertEquals("https://europepmc.org/article/MED/36161523", item.url)
        assertEquals("BMJ - BackgroundWeight loss was similar.", item.text)
        assertEquals("2022-09-26", item.publishedDate)
    }

    @Test
    fun `stack overflow questions carry answered state, score and tags`() {
        val body = """
            {"items":[{"title":"How to cancel a coroutine &quot;properly&quot;?","link":"https://stackoverflow.com/questions/1/x",
              "is_answered":true,"score":42,"tags":["kotlin","coroutines"],"creation_date":1700000000}],"quota_max":300}
        """.trimIndent()
        val item = parseStackExchange(body).single()
        assertEquals("How to cancel a coroutine \"properly\"?", item.title)
        assertEquals("Stack Overflow question, answered - score 42 - tags: kotlin, coroutines", item.text)
        assertEquals("2023-11-14", item.publishedDate)
    }

    @Test
    fun `github repos and hacker news stories parse`() {
        val repo = parseGithubRepos(
            """{"items":[{"full_name":"a/b","html_url":"https://github.com/a/b","description":"Deep research agent","stargazers_count":120,"language":"Python","pushed_at":"2026-10-30T10:00:00Z"}]}""",
        ).single()
        assertEquals("Deep research agent - 120 stars - Python", repo.text)
        assertEquals("2026-10-30", repo.publishedDate)

        val stories = parseHackerNews(
            """{"hits":[{"title":"Show HN: X","url":"https://x.example","points":10,"num_comments":3,"objectID":"99","created_at":"2026-01-02T00:00:00Z"},
                      {"title":"Ask HN: Y","objectID":"100"}]}""",
        )
        assertEquals("https://x.example", stories[0].url)
        assertEquals("https://news.ycombinator.com/item?id=100", stories[1].url)
    }

    @Test
    fun `broken or empty bodies give no results instead of failing`() {
        assertTrue(parseOpenAlex("not json").isEmpty())
        assertTrue(parseStackExchange("{}").isEmpty())
        assertTrue(parseEuropePmc("""{"resultList":{}}""").isEmpty())
    }

    @Test
    fun `interleaving puts each source's best first and drops repeats`() {
        fun item(url: String) = SearchResultItem(title = url, url = url, text = "")
        val out = interleave(listOf(listOf(item("a1"), item("a2"), item("x")), listOf(item("b1"), item("x"))))
        assertEquals(listOf("a1", "b1", "a2", "x"), out.map { it.url })
    }

    @Test
    fun `topic names map to kinds`() {
        assertEquals(VerticalKind.PAPERS, VerticalKind.of(" Papers "))
        assertEquals(VerticalKind.CODE, VerticalKind.of("code"))
        assertNull(VerticalKind.of("general"))
        assertNull(VerticalKind.of(null))
    }
}
