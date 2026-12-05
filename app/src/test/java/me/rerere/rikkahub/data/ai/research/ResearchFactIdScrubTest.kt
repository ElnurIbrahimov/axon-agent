package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F3 - fact ids never reach the reader as prose (lines taken from the 2026-11-18 bench reports). */
class ResearchFactIdScrubTest {

    @Test
    fun `reporting-verb references read as a source`() {
        val out = scrubBareFactIds("F1 states Bad Bunny topped the list four times. The claim rests on a single fact.")
        assertTrue(out, out.startsWith("One source states Bad Bunny"))
    }

    @Test
    fun `ranges and the supplied form are rewritten`() {
        assertEquals(
            "The wins are itemized separately in the cited sources, all Wikipedia-sourced.",
            scrubBareFactIds("The wins are itemized separately in F3–F5, all Wikipedia-sourced."),
        )
        assertEquals(
            "Is there a source confirming the home city beyond the supplied source?",
            scrubBareFactIds("Is there a source confirming the home city beyond the supplied F3?"),
        )
    }

    @Test
    fun `names that look like ids and real markers are left alone`() {
        val text = "The Formula F1 season opener moved to March [F2]."
        assertEquals(text, scrubBareFactIds(text))
        assertFalse(scrubBareFactIds("Prices fell [F3][F4].").contains("source"))
    }

    @Test
    fun `the whole conversion leaves no bare id behind`() {
        val facts = listOf(ResearchFact(id = "F1", sourceId = "aa11aa", text = "t", quote = "q"))
        val sources = listOf(ResearchSource(id = "aa11aa", title = "S", url = "https://a.example", domain = "a.example"))
        val out = factMarkersToCitations("F1 states prices fell [F1].", facts, sources)
        assertTrue(out, out.startsWith("One source states prices fell"))
        assertTrue(out, out.contains("[citation,a.example](aa11aa)"))
        assertFalse(out, out.contains("F1"))
    }
}
