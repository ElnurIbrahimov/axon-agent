package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * dig 05 F2 - the single citation resolver must cover both producers (search_web items and
 * deep_research sources) and report misses as null so the UI can say so (F3).
 */
class CitationResolutionTest {

    private fun tool(name: String, output: String, executed: Boolean = true) = UIMessagePart.Tool(
        toolCallId = "t1",
        toolName = name,
        input = "{}",
        output = listOf(UIMessagePart.Text(output)),
        approvalState = me.rerere.ai.ui.ToolApprovalState.Auto,
    )

    @Test
    fun `search_web items resolve`() {
        val parts = listOf(
            tool("search_web", """{"items":[{"id":"ab12cd","url":"https://a.com/x"},{"id":"ef34a0","url":"https://b.com/y"}]}"""),
        )
        assertEquals("https://a.com/x", resolveCitationUrl(parts, "ab12cd"))
        assertEquals("https://b.com/y", resolveCitationUrl(parts, "ef34a0"))
    }

    @Test
    fun `deep_research sources resolve`() {
        // The F2 regression: research chips were unresolvable because the resolver only
        // knew search_web.
        val parts = listOf(
            tool("deep_research", """{"status":"succeeded","sources":[{"id":"zz99yy","url":"https://c.org/p"}]}"""),
        )
        assertEquals("https://c.org/p", resolveCitationUrl(parts, "zz99yy"))
    }

    @Test
    fun `misses and unrelated tools return null`() {
        val parts = listOf(
            tool("search_web", """{"items":[{"id":"ab12cd","url":"https://a.com/x"}]}"""),
            tool("web_extract", """{"id":"ab12cd","url":"https://other.com"}"""),
        )
        assertNull(resolveCitationUrl(parts, "nothere"))
        assertNull(resolveCitationUrl(emptyList(), "ab12cd"))
    }

    @Test
    fun `unexecuted tools are ignored`() {
        val parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "t1",
                toolName = "search_web",
                input = "{}",
                output = emptyList(),
                approvalState = me.rerere.ai.ui.ToolApprovalState.Pending,
            ),
        )
        assertNull(resolveCitationUrl(parts, "ab12cd"))
    }

    @Test
    fun `annotated production payloads with eight-character ids resolve`() {
        // Real search_web ids are a 6-char call prefix plus a 2-char index. The output is
        // stored WITH the untrusted-content provenance header, which the resolver must read
        // through without exposing it to the model differently.
        val json = """{"items":[{"id":"abc12300","url":"https://real-source.com/page","title":"Real"}]}"""
        val raw = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = "search_web",
            input = "{}",
            output = listOf(UIMessagePart.Text(json)),
            approvalState = me.rerere.ai.ui.ToolApprovalState.Auto,
        )
        val annotated = raw.copy(
            output = me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.annotate(
                raw.toolName,
                raw.output,
            ),
        )
        val before = annotated.output
        assertEquals("https://real-source.com/page", resolveCitationUrl(listOf(annotated), "abc12300"))
        assertEquals("resolution must not rewrite stored output", before, annotated.output)
    }

    @Test
    fun `a malformed row does not hide a later valid row`() {
        val json = """{"items":[1,{"id":"abc12300","url":"https://real-source.com/page"}]}"""
        val tool = tool("search_web", json)
        assertEquals("https://real-source.com/page", resolveCitationUrl(listOf(tool), "abc12300"))
    }

    /** Research upgrade R3.4 - a tapped citation shows the words it rests on. */
    @Test
    fun `a research citation carries its title, date and quotes`() {
        val parts = listOf(
            tool(
                "deep_research",
                """{"status":"succeeded","sources":[{"id":"zz99yy","title":"Kakapo count","url":"https://c.org/p",""" +
                    """"domain":"c.org","published":"2023-05-01","snippet":"page text","quotes":["252 birds in 2022"]}]}""",
            ),
        )
        val source = resolveCitationSource(parts, "zz99yy")!!
        assertEquals("Kakapo count", source.title)
        assertEquals("c.org", source.domain)
        assertEquals("2023-05-01", source.published)
        assertEquals(listOf("252 birds in 2022"), source.quotes)
    }

    @Test
    fun `a search citation offers the page passages it was read from`() {
        val parts = listOf(
            tool(
                "search_web",
                """{"items":[{"id":"ab12cd","title":"Kakapo","url":"https://www.a.com/x","publishedDate":"2024-01-02",""" +
                    """"text":"caption","passages":["The population reached 252 birds."]}]}""",
            ),
        )
        val source = resolveCitationSource(parts, "ab12cd")!!
        assertEquals("a.com", source.domain)
        assertEquals("2024-01-02", source.published)
        assertEquals(listOf("The population reached 252 birds."), source.quotes)
        // No passages: the caption is all there is, and it is labelled as such.
        val captionOnly = resolveCitationSource(
            listOf(tool("search_web", """{"items":[{"id":"ef34a0","url":"https://b.com/y","text":"caption only"}]}""")),
            "ef34a0",
        )!!
        assertEquals(emptyList<String>(), captionOnly.quotes)
        assertEquals("caption only", captionOnly.snippet)
    }

    @Test
    fun `open at passage links straight to the quoted words`() {
        assertEquals(
            "https://a.com/p#:~:text=252%20birds%20in%202022%2C%20up%2D1",
            textFragmentUrl("https://a.com/p#top", "252 birds in 2022, up-1"),
        )
        // A long quote is matched by its first and last words.
        val long = "The kakapo population reached 252 birds in 2022 after a record breeding season on the outer islands."
        assertEquals(
            "https://a.com/p#:~:text=The%20kakapo%20population%20reached%20252,the%20outer%20islands.",
            textFragmentUrl("https://a.com/p", long),
        )
    }
}
