package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R4/R5 - the checker sees the text around a quote, and a mis-cited sentence is re-cited, not deleted. */
class ResearchRecitationTest {

    @Test
    fun `the context around a quote is kept, trimmed to the window`() {
        val page = "a".repeat(1_000) + " In 2024 the pack price fell to 152 dollars per kWh, the survey found, for cars only. " + "b".repeat(1_000)
        val around = contextAround(page, "fell to 152 dollars per kWh")
        assertNotNull(around)
        assertTrue(around!!.contains("for cars only"))
        assertTrue(around.length < 2 * QUOTE_CONTEXT_CHARS + 80)
        assertNull(contextAround(page, "never said anywhere on the page"))
    }

    @Test
    fun `other facts are offered, never the ones already cited`() {
        val draft = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n"
        val facts = listOf(
            ResearchFact(id = "F1", sourceId = "a", text = "Lithium prices rose in 2022.", quote = "lithium prices rose"),
            ResearchFact(id = "F2", sourceId = "b", text = "Pack prices fell to 152 USD/kWh in 2024.", quote = "fell to 152 dollars per kWh in 2024"),
        )
        val alternatives = alternativeFacts(draftClaims(draft), facts)
        assertEquals(listOf("F2"), alternatives[0]?.map { it.id })
    }

    @Test
    fun `a re-cite verdict keeps the sentence and moves its citation`() {
        val draft = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1]. Prices will keep falling forever [F1].\n"
        val claims = draftClaims(draft)
        val (report, stats) = applyClaimVerdicts(
            draft,
            claims,
            listOf(ClaimVerdict(1, 'R', "F2"), ClaimVerdict(2, 'U', null)),
            // The checker was shown F2 for the first sentence.
            alternatives = mapOf(0 to listOf(ResearchFact(id = "F2", sourceId = "b", text = "Pack prices fell.", quote = "fell to 152"))),
        )
        assertTrue(report, report.contains("Pack prices fell to 152 USD/kWh in 2024. [F2]"))
        assertFalse(report.contains("forever"))
        assertEquals(1, stats.recited)
        assertEquals(1, stats.removed)
        assertEquals(1, stats.supported)
    }

    @Test
    fun `the checker is told about re-citing and sees the context`() {
        val claims = draftClaims("## Answer\nPrices fell [F1].\n")
        val fact = ResearchFact(id = "F1", sourceId = "a", text = "t", quote = "fell", context = "Prices fell for cars only.")
        val prompt = claimCheckPrompt(claims, mapOf("F1" to fact), mapOf(0 to listOf(fact.copy(id = "F9"))))
        assertTrue(prompt.contains("around it: \"Prices fell for cars only.\""))
        assertTrue(prompt.contains("other evidence F9"))
        assertTrue(prompt.contains("|R|F12"))
    }
}
