package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolCitationSourcesTest {

    private fun tool(name: String, json: String) = UIMessagePart.Tool(
        toolCallId = "t1",
        toolName = name,
        input = "{}",
        output = listOf(UIMessagePart.Text(json)),
        approvalState = me.rerere.ai.ui.ToolApprovalState.Auto,
    )

    @Test
    fun `annotated search results produce one row per opaque id`() {
        val json = """{"items":[
            {"id":"abc12300","url":"https://www.real-source.com/page","title":"Real"},
            {"id":"abc12301","url":"https://other.example.org/x","title":"Other"}
        ]}"""
        val parts = listOf(tool("search_web", json)).map { part ->
            part.copy(
                output = ToolResultProvenance.annotate("search_web", part.output),
            )
        }
        val sources = collectToolCitationSources(parts)
        assertEquals(2, sources.size)
        assertEquals("abc12300", sources[0].id)
        assertEquals("Real", sources[0].title)
        assertEquals("real-source.com", sources[0].host)
        assertEquals("other.example.org", sources[1].host)
    }

    @Test
    fun `research and digest sources are included`() {
        val parts = listOf(
            tool("deep_research", """{"sources":[{"id":"zz99yy","url":"https://c.org/p"}]}"""),
            tool("research_digest", """{"sources":[{"id":"dd11ee","url":"https://d.org/q"}]}"""),
        )
        val sources = collectToolCitationSources(parts)
        assertEquals(listOf("zz99yy", "dd11ee"), sources.map { it.id })
        assertEquals("d.org", sources[1].host)
    }

    @Test
    fun `malformed rows are skipped and duplicates keep the first row`() {
        val json = """{"items":[
            1,
            {"id":"abc12300","url":"https://real-source.com/page"},
            {"id":"abc12300","url":"https://duplicate.example/x"}
        ]}"""
        val sources = collectToolCitationSources(listOf(tool("search_web", json)))
        assertEquals(1, sources.size)
        assertEquals("real-source.com", sources[0].host)
    }

    @Test
    fun `unexecuted and unrelated tools contribute nothing`() {
        val pending = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = "search_web",
            input = "{}",
            output = emptyList(),
            approvalState = me.rerere.ai.ui.ToolApprovalState.Pending,
        )
        val unrelated = tool("web_extract", """{"items":[{"id":"x","url":"https://x.y"}]}""")
        assertTrue(collectToolCitationSources(listOf(pending, unrelated)).isEmpty())
    }
}
