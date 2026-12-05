package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchClaimCheckTest {

    private val draft = """
        ## Answer
        Prices fell to 152 USD/kWh in 2024 [F1]. They will keep falling forever [F1]. Cells last 6000 cycles [F2].

        ## Costs
        - Installation is cheap everywhere [F3].
        A sentence with no citation stays.

        ## Open questions
        Whether prices fall further [F1].
    """.trimIndent()

    @Test
    fun `cited sentences are found outside headings and trailing lists`() {
        val claims = draftClaims(draft)
        assertEquals(4, claims.size)
        assertEquals(listOf("F1"), claims[0].factIds)
        assertEquals("Installation is cheap everywhere [F3].", claims[3].sentence)
    }

    @Test
    fun `verdict lines are parsed and junk is ignored`() {
        val verdicts = parseClaimVerdicts("1|S\n2|P|Prices fell in 2024\nnoise\n3|U\n9|S\n2|S", 4)
        assertEquals(listOf(1, 2, 3), verdicts.map { it.index })
        assertEquals('P', verdicts[1].kind)
        assertEquals("Prices fell in 2024", verdicts[1].rewrite)
    }

    @Test
    fun `only failing sentences change`() {
        val claims = draftClaims(draft)
        val verdicts = listOf(
            ClaimVerdict(1, 'S', null),
            ClaimVerdict(2, 'P', "Prices fell in 2024"),
            ClaimVerdict(3, 'S', null),
            ClaimVerdict(4, 'U', null),
        )
        val (report, stats) = applyClaimVerdicts(draft, claims, verdicts)
        assertTrue(report.contains("Prices fell to 152 USD/kWh in 2024 [F1]."))
        assertTrue(report.contains("Prices fell in 2024. [F1]"))
        assertFalse(report.contains("keep falling forever"))
        assertFalse(report.contains("Installation is cheap everywhere"))
        assertTrue(report.contains("A sentence with no citation stays."))
        assertTrue(report.contains("Whether prices fall further [F1]."))
        assertEquals(ClaimStats(checked = 4, supported = 2, corrected = 1, removed = 1), stats)
    }

    @Test
    fun `the check prompt carries each claim's quotes`() {
        val facts = mapOf("F1" to ResearchFact("F1", "s", "Prices fell.", "fell to 152 dollars"))
        val prompt = claimCheckPrompt(listOf(DraftClaim("Prices fell [F1].", listOf("F1"), 0)), facts)
        assertTrue(prompt.contains("1. Claim: Prices fell."))
        assertTrue(prompt.contains("F1 quote: \"fell to 152 dollars\""))
    }

    @Test
    fun `a marker after the full stop stays with its own sentence`() {
        val claims = draftClaims("X rose. [F1] Y fell [F2].\n- Prices fell in 2024. [F3]\nCells last long [F4][F5] Costs fell [F6].")
        assertEquals(
            listOf("X rose. [F1]", "Y fell [F2].", "Prices fell in 2024. [F3]", "Cells last long [F4][F5]", "Costs fell [F6]."),
            claims.map { it.sentence },
        )
        assertEquals(listOf(listOf("F1"), listOf("F2"), listOf("F3"), listOf("F4", "F5"), listOf("F6")), claims.map { it.factIds })
    }

    @Test
    fun `a removed claim is cut from its own place, not from an identical sentence earlier`() {
        val draft = """
            ## Answer
            Prices fell in 2024 [F1]. Prices rose in 2023. [F1] Cells last 6000 cycles [F2].

            ## Durability
            Cells last 6000 cycles [F2]. Warranties cover 8 years [F3].
        """.trimIndent()
        val claims = draftClaims(draft)
        assertEquals("Prices rose in 2023. [F1]", claims[1].sentence)
        assertEquals("Cells last 6000 cycles [F2].", claims[3].sentence)
        val (report, _) = applyClaimVerdicts(
            draft,
            claims,
            listOf(ClaimVerdict(2, 'U', null), ClaimVerdict(4, 'U', null), ClaimVerdict(5, 'P', "Warranties cover 5 years")),
        )
        val (answer, durability) = report.split("## Durability")
        assertTrue(answer.contains("Prices fell in 2024 [F1]. Cells last 6000 cycles [F2]."))
        assertFalse(report.contains("Prices rose"))
        assertFalse(durability.contains("Cells last"))
        assertEquals("Warranties cover 5 years. [F3]", durability.trim())
    }

    private val offeredF5 = ResearchFact("F5", "s5", "Prices fell to 152 USD/kWh in 2024.", "152 dollars per kWh")

    @Test
    fun `an R verdict naming a fact never offered for that sentence removes it`() {
        // "Cite a different fact" took any id: one that does not exist was dropped at citation time
        // and the sentence still counted as supported, and one the checker never saw was attached.
        val claims = draftClaims(draft)
        val (report, stats) = applyClaimVerdicts(
            draft,
            claims,
            listOf(ClaimVerdict(1, 'R', "F9"), ClaimVerdict(3, 'R', "F5")),
            // F5 was offered for the first sentence only.
            alternatives = mapOf(0 to listOf(offeredF5)),
        )
        assertFalse(report, report.contains("Prices fell to 152 USD/kWh in 2024"))
        assertFalse(report, report.contains("Cells last 6000 cycles"))
        assertEquals(2, stats.removed)
        assertEquals(0, stats.recited)
        assertEquals(0, stats.supported)
    }

    @Test
    fun `an offered fact is cited instead`() {
        val claims = draftClaims(draft)
        val (report, stats) = applyClaimVerdicts(
            draft,
            claims,
            listOf(ClaimVerdict(1, 'R', "F5")),
            alternatives = mapOf(0 to listOf(offeredF5)),
        )
        assertTrue(report, report.contains("Prices fell to 152 USD/kWh in 2024. [F5]"))
        assertEquals(1, stats.recited)
        assertEquals(1, stats.supported)
    }
}
