package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Big Deep reports are outlined first and written section by section from each section's own facts. */
class ResearchSectionsTest {

    private val ids = setOf("F1", "F2", "F3", "F4")

    @Test
    fun `the outline keeps usable sections, their known facts and the follow-ups`() {
        val raw = """{"answer_facts":["F1","F9"],
            "sections":[
              {"heading":"## Prices over time","facts":["F2","F3"]},
              {"heading":"Open questions","facts":["F4"]},
              {"heading":"Costs","facts":["F9"]},
              {"heading":"Regional differences","facts":["F4","F1"]}
            ],
            "follow_ups":["What about 2025?","no"]}"""
        val outline = parseOutline(raw, ids)!!
        assertEquals(listOf("F1"), outline.answerFacts)
        assertEquals(
            "reserved headings and sections with no known fact are dropped",
            listOf(OutlineSection("Prices over time", listOf("F2", "F3")), OutlineSection("Regional differences", listOf("F4", "F1"))),
            outline.sections,
        )
        assertEquals(listOf("What about 2025?"), outline.followUps)
    }

    @Test
    fun `an outline without answer facts or with fewer than two sections is no outline`() {
        assertNull(parseOutline("""{"answer_facts":[],"sections":[{"heading":"One","facts":["F1"]},{"heading":"Two","facts":["F2"]}]}""", ids))
        assertNull(parseOutline("""{"answer_facts":["F1"],"sections":[{"heading":"One","facts":["F1"]}]}""", ids))
        assertNull(parseOutline("not json", ids))
    }

    @Test
    fun `a part's body loses fences and a heading the model added`() {
        assertEquals("Prices fell to 152 USD/kWh [F1].", sectionBody("```markdown\n## Prices\nPrices fell to 152 USD/kWh [F1].\n```"))
        assertNull(sectionBody("ok"))
    }

    @Test
    fun `the assembled report keeps the usual order and only the answer can be replaced`() {
        val report = assembleSectionedReport(
            "The answer is 152 [F1].",
            listOf("Prices" to "Body one [F2].", "Regions" to "Body two [F4]."),
            "- Something (sources disagree)",
            listOf("What next?"),
        )
        assertEquals(
            "## Answer\nThe answer is 152 [F1].\n\n## Prices\nBody one [F2].\n\n## Regions\nBody two [F4].\n\n" +
                "## Open questions\n- Something (sources disagree)\n\n## Follow-ups\n- What next?",
            report,
        )
        val replaced = replaceAnswerSection(report, "Now it is 139 [F3].")!!
        assertTrue(replaced, replaced.startsWith("## Answer\nNow it is 139 [F3].\n\n## Prices\nBody one [F2]."))
        assertTrue(replaced.endsWith("## Follow-ups\n- What next?"))
    }

    @Test
    fun `open questions are the claims a reader should not take as settled`() {
        val claims = listOf(
            ResearchClaim("C1", "Prices fell", 3, status = CLAIM_CONSENSUS),
            ResearchClaim("C2", "Cells will halve again", 2, status = CLAIM_DISPUTED),
            ResearchClaim("C3", "One plant closed", 1, status = CLAIM_SINGLE_SOURCE),
        )
        assertEquals(
            "- Cells will halve again (sources disagree)\n- One plant closed (rests on a single source)",
            openQuestionsFromClaims(claims),
        )
        assertTrue(openQuestionsFromClaims(claims.take(1)).contains("None of the key claims"))
    }
}
