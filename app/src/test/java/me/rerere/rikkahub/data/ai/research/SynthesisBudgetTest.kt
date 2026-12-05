package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4.7 - the synthesis prompt has a bounded quoted-source budget and every
 * cut is explicit (per-source marker + coverage note), plus P1.4.8's merge-anchor helper.
 */
class SynthesisBudgetTest {

    @Test
    fun `short excerpts pass through untruncated`() {
        val (text, truncated) = synthesisSourceExcerpt("short page", 100)
        assertEquals("short page", text)
        assertFalse(truncated)
    }

    @Test
    fun `over-budget excerpts are cut with an explicit marker`() {
        val page = "word ".repeat(100) // 500 chars
        val (text, truncated) = synthesisSourceExcerpt(page, 200)
        assertTrue(truncated)
        assertTrue("size is respected", text.length <= 200 + "…[truncated 300 chars]".length)
        assertTrue("the model can see the cut", text.contains("…[truncated 300 chars]"))
        assertFalse("no mid-word cut when a boundary exists", text.endsWith("wor"))
    }

    @Test
    fun `a tiny budget still yields a hard cut`() {
        val (text, truncated) = synthesisSourceExcerpt("abcdefghij", 4)
        assertTrue(truncated)
        assertTrue(text.startsWith("abcd"))
        assertTrue(text.contains("…[truncated 6 chars]"))
    }

    private val engine = DeepResearchEngine({ _, _, _, _ -> null }, { _, _, _ -> emptyList() }, { it })

    private fun page(id: String, text: String) =
        ResearchSource(id = id, title = id, url = "https://$id.example/", domain = "$id.example", text = text)

    @Test
    fun `the prompt keeps every source under the total budget and discloses the cut`() {
        val long = (1..400).joinToString("\n\n") { "Paragraph $it about battery storage and grid prices in some detail." }
        val sources = (1..12).map { page("s$it", long) }
        val prompt = engine.synthesisPrompt("battery storage prices", sources)
        val quoted = Regex("<<<SOURCE id=[^>]+>>>\\n(.*?)\\n<<<END SOURCE", RegexOption.DOT_MATCHES_ALL)
            .findAll(prompt).sumOf { it.groupValues[1].length }
        assertTrue("quoted material stays near the 36k total budget", quoted <= 36_000 + 12 * 60)
        assertTrue(prompt.contains("Coverage note: 12 of 12 source"))
    }

    @Test
    fun `a fact deep in a long page reaches the writer`() {
        val filler = (1..150).joinToString("\n\n") { "Paragraph $it describes unrelated gardening routines." }
        val text = filler + "\n\nThe pack price fell to 152 dollars per kWh in 2024.\n\n" + filler
        val prompt = engine.synthesisPrompt("battery pack price per kWh", listOf(page("a", text)))
        assertTrue(prompt.contains("152 dollars per kWh"))
    }
}
