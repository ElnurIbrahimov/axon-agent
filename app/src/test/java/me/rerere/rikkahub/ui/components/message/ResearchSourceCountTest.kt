package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.research.ResearchResult
import me.rerere.rikkahub.data.ai.research.ResearchSource
import me.rerere.rikkahub.data.ai.tools.deepResearchEnvelope
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * audit-2026-10-23 4.4 - "Sources (N)" counted every gathered id, including pages the engine never
 * read: a fetch that failed or timed out stays in the list as a search hit carrying a read error
 * and no text. The badge therefore claimed sources the report never drew on.
 *
 * The envelope is the real one (deepResearchEnvelope writes `read_error` and `snippet`); the
 * collector used to look for `readError` and `text`, so the filter never fired.
 */
class ResearchSourceCountTest {

    private fun part(toolName: String, json: String) = UIMessagePart.Tool(
        toolCallId = "c1",
        toolName = toolName,
        input = """{}""",
        output = listOf(UIMessagePart.Text(json)),
    )

    private fun source(id: String, text: String? = null, readError: String? = null) =
        ResearchSource(id = id, title = id, url = "https://$id.example.com/", domain = "$id.example.com", text = text, readError = readError)

    private fun envelope(vararg sources: ResearchSource) =
        deepResearchEnvelope(ResearchResult(status = ResearchResult.STATUS_SUCCEEDED, reportMd = "report", sources = sources.toList()), "run1")

    @Test
    fun `a never-read research source is not citable`() {
        val json = envelope(
            source("s1", text = "body"),
            source("s2", readError = "timeout"),
            source("s3", readError = "fetch_disabled"),
        )
        val sources = collectToolCitationSources(listOf(part("deep_research", json)))
        assertEquals(listOf("s1"), sources.map { it.id })
    }

    @Test
    fun `a digest's never-read source is not citable either`() {
        val json = envelope(source("s1", text = "body"), source("s2", readError = "http_403"))
        val sources = collectToolCitationSources(listOf(part("research_digest", json)))
        assertEquals(listOf("s1"), sources.map { it.id })
    }

    @Test
    fun `a source with a snippet but a failed read is still citable`() {
        // The engine labels it "[unread: timeout - snippet only]", which is honest: the report may
        // cite what the snippet said.
        val json = envelope(source("s1", text = "snippet", readError = "timeout"))
        val sources = collectToolCitationSources(listOf(part("deep_research", json)))
        assertEquals(listOf("s1"), sources.map { it.id })
    }

    @Test
    fun `search results carry no read error and stay citable`() {
        val sources = collectToolCitationSources(
            listOf(part("search_web", """{"items":[{"id":"w1","url":"https://a.com/1"}]}""")),
        )
        assertEquals(listOf("w1"), sources.map { it.id })
    }

    @Test
    fun `an unread source does not displace a read one with the same id`() {
        val sources = collectToolCitationSources(
            listOf(
                part("deep_research", envelope(source("s1", readError = "timeout"))),
                part("deep_research", envelope(source("s1", text = "body"))),
            ),
        )
        assertEquals(listOf("s1"), sources.map { it.id })
    }
}
