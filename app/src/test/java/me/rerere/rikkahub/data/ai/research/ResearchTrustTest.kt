package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R9 - the report says how far to trust it, and the live card shows the answer before the checks end. */
class ResearchTrustTest {

    @Test
    fun `the trust line counts what held up, what was not checked, conditions and pages`() {
        val stats = ClaimStats(checked = 16, supported = 12, corrected = 2, removed = 2, unchecked = 1)
        val answer = AnswerCheck(
            conditions = listOf(
                AnswerCondition("in 2024", CONDITION_MET, emptyList()),
                AnswerCondition("per kWh", CONDITION_MET, emptyList()),
                AnswerCondition("for cars", CONDITION_UNKNOWN, emptyList()),
            ),
            alternative = null,
            searches = emptyList(),
        )
        assertEquals(
            "> 14 of 16 checked sentences held up against their sources · 1 not checked · " +
                "2 of 3 conditions of the question met · 12 pages read\n\n",
            trustLine(stats, answer, 12),
        )
        assertEquals("> 1 page read\n\n", trustLine(null, null, 1))
        assertEquals("", trustLine(null, null, 0))
    }

    @Test
    fun `the draft preview is the answer in plain text`() {
        val report = UNCHECKED_DRAFT_NOTE + "## Answer\nPack prices fell to 152 USD/kWh in 2024 [citation,a.example](aa11aa).\n" +
            "They fell again in 2025 [citation,b.example](bb22bb).\n\n## Evidence\nLong detail.\n"
        assertEquals("Pack prices fell to 152 USD/kWh in 2024. They fell again in 2025.", draftPreview(report))
        val long = "## Answer\n" + "word ".repeat(400)
        val cut = draftPreview(long)!!
        assertTrue(cut.length <= DRAFT_PREVIEW_CHARS + 1)
        assertTrue(cut.endsWith("…"))
        assertNull(draftPreview(UNCHECKED_DRAFT_NOTE))
    }

    @Test
    fun `the live card keeps the latest draft of a running run only`() {
        ResearchLive.start("trust-run", 1L)
        ResearchLive.draft("trust-run", "## Answer\nFirst draft.\n")
        assertEquals("First draft.", ResearchLive.current("trust-run")?.draft)
        ResearchLive.draft("other-run", "## Answer\nIgnored.\n")
        assertNull(ResearchLive.current("other-run"))
        ResearchLive.finish("trust-run")
    }
}
