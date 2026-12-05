package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F1 - a report is only "checked" when its sentences got verdicts. The saved bench runs of
 * 2026-11-18 had no sentence verdicts at all in 10 of 20 reports, and those reports read as
 * checked; pages whose extraction timed out simply lost their facts.
 */
class ResearchHonestCheckTest {

    private val settings = Settings()
    private val page = (1..60).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\n" +
        (1..20).joinToString("\n\n") { "Closing paragraph $it about weather." }
    private val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")
    private val goodFacts =
        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""
    private val writer = "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"

    /** Long enough for more passages than the retry keeps (1,200 characters each). */
    private val longPage = (1..200).joinToString("\n\n") { "Paragraph $it covers unrelated gardening routines in some detail." } +
        "\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\n" +
        (1..40).joinToString("\n\n") { "Closing paragraph $it about the weather this season." }

    private fun engine(
        check: (attempt: Int) -> String?,
        extraction: (attempt: Int) -> String? = { goodFacts },
        text: String = page,
    ): DeepResearchEngine {
        var checks = 0
        var extracts = 0
        return DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> extraction(++extracts)
                    prompt.contains("sufficient to answer") -> "NONE"
                    prompt.contains("from checked evidence") -> writer
                    prompt.contains("Check each claim") -> check(++checks)
                    prompt.contains("cited research report") -> "LEGACY [citation,a.example](aa11aa)"
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(found) },
            read = { it.copy(text = text) },
        )
    }

    @Test
    fun `a check that gives no verdict at all is reported as not checked`() = runBlocking {
        val result = engine(check = { null }).run(settings, "battery pack price per kWh")
        assertEquals(0, result.claims?.checked)
        assertEquals(1, result.claims?.unchecked)
        assertTrue(result.reportMd, result.reportMd.contains("could be checked against their sources"))
        assertFalse(result.reportMd.contains("Claims checked against their sources"))
    }

    @Test
    fun `claims left without a verdict are asked once more`() = runBlocking {
        val result = engine(check = { attempt -> if (attempt == 1) null else "1|S" }).run(settings, "battery pack price per kWh")
        assertEquals(1, result.claims?.checked)
        assertEquals(0, result.claims?.unchecked)
        assertTrue(result.reportMd.contains("Claims checked against their sources: 1"))
    }

    @Test
    fun `a page whose extraction found nothing is retried over fewer passages`() = runBlocking {
        val result = engine(check = { "1|S" }, extraction = { attempt -> if (attempt == 1) """{"facts":[]}""" else goodFacts }, text = longPage)
            .run(settings, "battery pack price per kWh")
        assertEquals(1, result.facts.size)
        assertEquals(result.extraction.toString(), 1, result.extraction?.empty)
        assertEquals(result.extraction.toString(), 1, result.extraction?.recovered)
    }

    @Test
    fun `verdicts count what they cover and the note says what was not checked`() {
        val draft = "## Answer\nA rose [F1]. B fell [F2].\n"
        val claims = draftClaims(draft)
        val (_, stats) = applyClaimVerdicts(draft, claims, listOf(ClaimVerdict(1, 'S', null)))
        assertEquals(1, stats.checked)
        assertEquals(1, stats.unchecked)
        assertTrue(claimStatsNote(stats).contains("not checked 1"))
        assertTrue(claimStatsNote(ClaimStats(0, 0, 0, 0, unchecked = 3)).contains("None of the 3 cited sentences"))
    }
}
