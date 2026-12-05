package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R3.5 - the full-screen report reader. */
class ResearchReportReaderTest {

    private val sources = listOf(
        ResearchSource(
            id = "aa11aa", title = "Battery survey", url = "https://a.example/s", domain = "a.example",
            publishedDate = "2024-05-01", quotes = listOf("fell to 152 dollars per kWh in 2024"),
        ),
        ResearchSource(id = "bb22bb", title = "Opinion piece", url = "https://b.example/o", domain = "b.example"),
    )

    private val report = listOf(
        "Intro line.",
        "",
        "## Answer",
        "Pack prices fell to 152 USD/kWh in 2024 [citation,a.example](aa11aa). Costs will halve soon [citation,b.example](bb22bb).",
        "- Lithium iron phosphate is cheaper. [citation,a.example](aa11aa)",
        "",
        "## Open questions",
        "- Will it last? [citation,a.example](aa11aa)",
        "",
        "_Claims checked against their sources: 4 · supported 2 · narrowed 1 · removed 1._",
    ).joinToString("\n")

    @Test
    fun `the report is cut into sections at its headings`() {
        val sections = reportSections(report)
        assertEquals(listOf(null, "Answer", "Open questions"), sections.map { it.title })
        assertEquals("Intro line.", sections[0].body)
        assertTrue(sections[1].body.startsWith("Pack prices"))
    }

    @Test
    fun `the claims badge counts supported and narrowed sentences`() {
        assertEquals(3 to 4, claimsVerified(report))
        assertNull(claimsVerified("no note here"))
    }

    @Test
    fun `cited sentences are found, and a marker after the full stop stays with its sentence`() {
        val claims = reportClaims(report)
        assertEquals(3, claims.size)
        assertEquals("Pack prices fell to 152 USD/kWh in 2024.", claims[0].sentence)
        assertEquals(listOf("aa11aa"), claims[0].sourceIds)
        assertEquals("Lithium iron phosphate is cheaper.", claims[2].sentence)
        assertEquals(listOf("aa11aa"), claims[2].sourceIds)
        assertFalse(claims.any { it.sentence.contains("Will it last") })
    }

    @Test
    fun `a second opinion checks only what has quotes and names what failed`() = runBlocking {
        val prompts = mutableListOf<String>()
        val opinion = secondOpinion(report, sources) { prompt -> prompts += prompt; "1|S\n2|U" }!!
        assertEquals(2, opinion.checked)
        assertEquals(1, opinion.supported)
        assertEquals(listOf("Lithium iron phosphate is cheaper."), opinion.unsupported)
        // "Costs will halve" cites a source with no quote: it cannot be checked.
        assertEquals(1, opinion.unchecked)
        assertTrue(prompts.single().contains("Quote: \"fell to 152 dollars per kWh in 2024\""))
        assertFalse(prompts.single().contains("Costs will halve"))
    }

    @Test
    fun `no verdicts from the model means no opinion`() = runBlocking {
        assertNull(secondOpinion(report, sources) { null })
    }

    @Test
    fun `the portable copy numbers its citations and lists the sources`() {
        val text = portableReport("Battery prices?", report, sources)
        assertTrue(text.startsWith("# Battery prices?"))
        assertTrue(text.contains("Pack prices fell to 152 USD/kWh in 2024 [1]. Costs will halve soon [2]."))
        assertTrue(text.contains("## Sources\n1. Battery survey - a.example, 2024-05-01 - https://a.example/s"))
        assertTrue(text.contains("2. Opinion piece - b.example - https://b.example/o"))
        assertFalse(text.contains("[citation,"))
    }

    @Test
    fun `the second opinion sees the quote a sentence rests on`() {
        // R6.6: a source kept three quotes and the checker got all of them, not the one that mattered.
        val quotes = listOf(
            "Paragraph about the weather in May",
            "Sales of the firm rose in March",
            "The factory opened in 1998",
            "Staff grew to 400 people",
            "the pack price fell to 152 dollars per kWh in 2024",
        )
        assertEquals("the pack price fell to 152 dollars per kWh in 2024", quotesFor("Pack prices fell to 152 USD/kWh in 2024", quotes).first())
        val facts = (1..5).map { ResearchFact(id = "F$it", sourceId = "s1", text = "Fact $it", quote = "quote number $it") }
        assertEquals(5, me.rerere.rikkahub.data.ai.tools.sourceQuotes(facts, ResearchSource("s1", "T", "https://x.example", "x.example")).size)
    }

    @Test
    fun `citation ids stay unique across a whole run`() {
        // R6.9: ids were unique only within one search's results.
        val ids = (1..20_000).map { newCitationId() }
        assertEquals(ids.size, ids.toSet().size)
    }
}
