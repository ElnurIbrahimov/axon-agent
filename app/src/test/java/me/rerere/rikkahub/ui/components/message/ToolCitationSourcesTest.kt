package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolCitationSourcesTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an answer streaming after a deep research does not collect its sources again`() {
        // Keyed on the parts, every streamed chunk re-parsed the research envelope (tens of KB)
        // on the main thread. The reply's sources are remembered as the chat remembers them.
        val research = tool("deep_research", """{"sources":[{"id":"zz99yy","url":"https://c.org/p"}]}""")
        val parts = mutableStateOf(listOf(research, UIMessagePart.Text("The")))
        var shown: List<ToolCitationSource> = emptyList()
        compose.setContent { shown = rememberToolCitationSources(parts.value) }
        compose.waitForIdle()
        val before = toolSourceCollections

        for (chunk in listOf("The answer", "The answer so far", "The answer so far, longer")) {
            compose.runOnIdle { parts.value = listOf(research, UIMessagePart.Text(chunk)) }
            compose.waitForIdle()
        }

        assertEquals(before, toolSourceCollections)
        assertEquals(listOf("zz99yy"), shown.map { it.id })
        // A new research call is collected.
        compose.runOnIdle { parts.value = parts.value + tool("search_web", """{"items":[{"id":"w1","url":"https://w.org"}]}""").copy(toolCallId = "t2") }
        compose.waitForIdle()
        assertEquals(before + 1, toolSourceCollections)
        assertEquals(listOf("zz99yy", "w1"), shown.map { it.id })
    }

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

    @Test
    fun `the sources are remembered on the research calls, not on the answer streaming after them`() {
        // The chat keys the collector on citationToolKey: the streamed answer must not change the
        // key, and every call the collector reads must.
        val research = tool("deep_research", """{"sources":[{"id":"zz99yy","url":"https://c.org/p"}]}""")
        val early = listOf(research, UIMessagePart.Text("The answer so"))
        val later = listOf(research, UIMessagePart.Text("The answer so far, a little longer"))
        assertEquals(citationToolKey(early), citationToolKey(later))
        assertEquals(collectToolCitationSources(early), collectToolCitationSources(later))

        for (name in listOf("search_web", "deep_research", "research_digest")) {
            val another = tool(name, """{"items":[{"id":"n1","url":"https://n.org"}],"sources":[{"id":"n1","url":"https://n.org"}]}""")
                .copy(toolCallId = "t-$name")
            val grown = later + another
            assertTrue(name, citationToolKey(grown) != citationToolKey(later))
            assertTrue(name, collectToolCitationSources(grown).any { it.id == "n1" })
        }
    }
}
