package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/** R9.1: every streamed chunk re-parsed every search result's JSON for the citation chips. */
class CitationToolKeyTest {

    @Test
    fun `streaming text does not change what the citations depend on`() {
        val search = UIMessagePart.Tool(toolCallId = "call_1", toolName = "search_web", input = "{}", output = listOf(UIMessagePart.Text("{}")))
        val keys = (1..50).map { n -> citationToolKey(listOf(search, UIMessagePart.Text("word ".repeat(n)))) }.toSet()
        assertEquals(setOf(listOf("call_1")), keys)
    }
}
