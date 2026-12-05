package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the user asked for the answer (a table, a timeframe, a comparison) is checked against the report. */
class ResearchRequirementsTest {

    @Test
    fun `the check parses each requirement and what is missing`() {
        val raw = """```json
            {"requirements":[
              {"text":"a comparison table","met":false,"missing":"no table"},
              {"text":"2024 data only","met":"yes"},
              {"text":"x","met":true}
            ]}```"""
        val check = parseRequirementCheck(raw)!!
        assertEquals(listOf("a comparison table", "2024 data only"), check.requirements.map { it.text })
        assertEquals(listOf(false, true), check.requirements.map { it.met })
        assertEquals("no table", check.requirements[0].missing)
        assertNull(parseRequirementCheck("no idea"))
        assertNull(parseRequirementCheck("""{"requirements":[]}"""))
    }

    @Test
    fun `the closing line counts what was met, added or left out`() {
        val all = RequirementCheck(listOf(Requirement("a table", true, null)))
        assertEquals("\n\n_Your requirements: 1 of 1 met._", requirementsNote(all))

        val added = RequirementCheck(listOf(Requirement("a table", false, "no table"), Requirement("2024 only", true, null)), added = listOf("a table"))
        assertEquals("\n\n_Your requirements: 1 of 2 met in the first draft; added: a table._", requirementsNote(added))
        assertEquals(RequirementStats(requirements = 2, met = 2, added = listOf("a table")), added.stats())

        val open = RequirementCheck(listOf(Requirement("a table", false, "no table")))
        assertEquals("\n\n_Your requirements: 0 of 1 met; not met: a table._", requirementsNote(open))
        assertEquals(RequirementStats(requirements = 1, met = 0, unmet = listOf("a table")), open.stats())
    }

    @Test
    fun `an added section goes before the open questions and keeps nothing else`() {
        val report = "## Answer\nA [F1].\n\n## Prices\nB [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"
        val section = parseAddedSection("Sure, here it is:\n## Comparison\n| a | b |\n|---|---|\n| 1 [F1] | 2 |\n\n## Open questions\nRepeat.")!!
        assertEquals("## Comparison\n| a | b |\n|---|---|\n| 1 [F1] | 2 |", section)
        val merged = insertBeforeOpenQuestions(report, section)
        assertTrue(merged, merged.indexOf("## Comparison") in merged.indexOf("## Prices")..merged.indexOf("## Open questions"))
        assertEquals("only one open-questions section", 1, Regex("## Open questions").findAll(merged).count())
        assertTrue(insertBeforeOpenQuestions("## Answer\nA.", section).endsWith(section))
        assertNull("no heading, no section", parseAddedSection("I could not add it."))
    }

    @Test
    fun `the prompts carry the instructions and the report`() {
        val check = requirementCheckPrompt("As a table, 2024 only", "## Answer\nA [F1].")
        assertTrue(check.contains("checking a report against the user's requirements"))
        assertTrue(check.contains("As a table, 2024 only"))
        assertTrue(check.contains("## Answer"))
        val sources = listOf(ResearchSource(id = "s1", title = "T", url = "https://a.example", domain = "a.example"))
        val facts = listOf(ResearchFact(id = "F1", sourceId = "s1", text = "Packs cost 152 USD/kWh in 2024.", quote = "q"))
        val add = missingPartPrompt("Q", "## Answer\nA [F1].", listOf(Requirement("a comparison table", false, "no table")), facts, sources)
        assertTrue(add.contains("writing a missing part of a research report"))
        assertTrue(add.contains("a comparison table (no table)"))
        assertTrue(add.contains("F1 (a.example): Packs cost 152 USD/kWh in 2024."))
        assertTrue("it sees the existing headings so it does not repeat them", add.contains("Existing sections: Answer"))
    }

    private val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")
    private val page = "The pack price fell to 152 dollars per kWh in 2024, the survey found."

    private fun engine(prompts: MutableList<String>) = DeepResearchEngine(
        complete = { _, prompt, _, _ ->
            prompts += prompt
            when {
                prompt.contains("planning web research") -> """["battery pack price"]"""
                prompt.contains("extracting evidence") ->
                    """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Pack prices fell to 152 USD/kWh in 2024."}]}"""
                prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                prompt.contains("Check each claim") -> "1|S"
                prompt.contains("checking a report against the user's requirements") ->
                    """{"requirements":[{"text":"a comparison table","met":false,"missing":"no table"}]}"""
                prompt.contains("writing a missing part of a research report") ->
                    "## Comparison\n| Year | Price |\n|---|---|\n| 2024 | 152 USD/kWh [F1] |"
                else -> null
            }
        },
        search = { _, _, _ -> listOf(found) },
        read = { it.copy(text = page) },
    )

    @Test
    fun `a missing requirement is added as its own section, checked, and counted`() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = engine(prompts).run(Settings(), "battery pack price per kWh", instructions = "Put it in a comparison table.")

        val report = result.reportMd
        assertTrue(report, report.indexOf("## Comparison") in report.indexOf("## Answer")..report.indexOf("## Open questions"))
        assertTrue(report, report.contains("| 2024 | 152 USD/kWh [citation,a.example](aa11aa) |"))
        assertTrue(report, report.contains("Your requirements: 0 of 1 met in the first draft; added: a comparison table."))
        assertEquals(RequirementStats(requirements = 1, met = 1, added = listOf("a comparison table")), result.requirements)
        assertEquals("the new section's claims are checked too", 2, prompts.count { it.contains("Check each claim") })
        assertTrue("the instructions reach planning", prompts.first { it.contains("planning web research") }.contains("Put it in a comparison table."))
    }

    @Test
    fun `without instructions there is no requirement check`() = runBlocking {
        val prompts = mutableListOf<String>()
        val result = engine(prompts).run(Settings(), "battery pack price per kWh")
        assertFalse(prompts.any { it.contains("checking a report against the user's requirements") })
        assertNull(result.requirements)
        assertFalse(result.reportMd.contains("Your requirements"))
    }
}
