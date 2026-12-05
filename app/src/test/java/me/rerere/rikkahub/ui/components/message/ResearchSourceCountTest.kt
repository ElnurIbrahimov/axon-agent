package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * audit-2026-10-23 4.4 - "Sources (N)" counted every gathered id, including pages the engine never
 * read: a fetch that failed or timed out stays in the list as a search hit carrying a `readError`
 * and no text. The badge therefore claimed sources the report never drew on.
 *
 * This drives the real collector rather than restating its rule.
 */
class ResearchSourceCountTest {

    private fun part(toolName: String, json: String) = UIMessagePart.Tool(
        toolCallId = "c1",
        toolName = toolName,
        input = """{}""",
        output = listOf(UIMessagePart.Text(json)),
    )

    @Test
    fun `a never-read research source is not citable`() {
        val sources = collectToolCitationSources(
            listOf(
                part(
                    "deep_research",
                    """{"sources":[
                        {"id":"s1","url":"https://a.com/1","text":"body"},
                        {"id":"s2","url":"https://b.com/2","readError":"timeout"},
                        {"id":"s3","url":"https://c.com/3","readError":"fetch_disabled","text":null}
                    ]}""",
                ),
            ),
        )
        assertEquals(listOf("s1"), sources.map { it.id })
    }

    @Test
    fun `a source with a snippet but a failed read is still citable`() {
        // The engine labels it "[unread: timeout - snippet only]", which is honest: the report may
        // cite what the snippet said.
        val sources = collectToolCitationSources(
            listOf(
                part(
                    "deep_research",
                    """{"sources":[{"id":"s1","url":"https://a.com/1","readError":"timeout","text":"snippet"}]}""",
                ),
            ),
        )
        assertEquals(listOf("s1"), sources.map { it.id })
    }

    @Test
    fun `search results carry no readError and stay citable`() {
        val sources = collectToolCitationSources(
            listOf(part("search_web", """{"items":[{"id":"w1","url":"https://a.com/1"}]}""")),
        )
        assertEquals(listOf("w1"), sources.map { it.id })
    }

    @Test
    fun `an unread source does not displace a read one with the same id`() {
        val sources = collectToolCitationSources(
            listOf(
                part(
                    "deep_research",
                    """{"sources":[{"id":"s1","url":"https://b.com/2","readError":"timeout"}]}""",
                ),
                part(
                    "deep_research",
                    """{"sources":[{"id":"s1","url":"https://a.com/1","text":"body"}]}""",
                ),
            ),
        )
        assertEquals(listOf("s1"), sources.map { it.id })
    }
}
