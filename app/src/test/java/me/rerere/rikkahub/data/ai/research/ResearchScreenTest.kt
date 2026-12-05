package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pages are chosen for reading by relevance, not only by site reputation. */
class ResearchScreenTest {

    @Test
    fun `screening picks parse into zero-based indexes, best first`() {
        assertEquals(listOf(2, 0), parseScreenPicks("[3, 1, 7]", size = 5, pick = 2))
        assertEquals(listOf(1, 3), parseScreenPicks("Here: ```[2, 2, 4, 0, -1]```", size = 5, pick = 4))
        assertEquals(emptyList<Int>(), parseScreenPicks("no idea", size = 5, pick = 2))
        assertEquals(emptyList<Int>(), parseScreenPicks(null, size = 5, pick = 2))
    }

    @Test
    fun `the team screen keeps its worker wording and the question-wide screen has none`() {
        val sources = listOf(ResearchSource(id = "a", title = "T", url = "https://a.example", domain = "a.example", text = "snippet"))
        assertTrue(screenPrompt("Q", "Prices", sources, 1).contains("This worker's focus area: Prices"))
        val wide = screenPrompt("Q", null, sources, 1)
        assertFalse(wide, wide.contains("worker"))
        assertTrue(wide, wide.contains("1. T | a.example | snippet"))
    }

    @Test
    fun `the research run reads the screened page before higher-trust pages it did not pick`() = runBlocking {
        val candidates = listOf(
            ResearchSource(id = "g1", title = "Agency one", url = "https://one.gov/a", domain = "one.gov"),
            ResearchSource(id = "g2", title = "Agency two", url = "https://two.gov/b", domain = "two.gov"),
            ResearchSource(id = "e3", title = "University", url = "https://three.edu/c", domain = "three.edu"),
            ResearchSource(id = "b4", title = "Field notes", url = "https://notes.example/d", domain = "notes.example"),
        )
        val read = mutableListOf<String>()
        var screenPrompt: String? = null
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") -> """["kakapo population"]"""
                    prompt.contains("choosing which web search results to read") -> {
                        screenPrompt = prompt
                        // Only the field notes hold the count.
                        "[4]"
                    }
                    prompt.contains("cited research report") -> "REPORT [citation,notes.example](b4)"
                    prompt.contains("sufficient to answer") -> "NONE"
                    else -> null
                }
            },
            search = { _, _, _ -> candidates },
            read = { source -> read += source.id; source.copy(text = "text of ${source.id}") },
        ).run(Settings(), "kakapo population", maxSources = 3)

        assertTrue("the screen saw every candidate", screenPrompt.orEmpty().contains("4. Field notes"))
        assertTrue(read.toString(), "b4" in read)
        assertFalse("the unpicked university page made way", "e3" in read)
    }

    @Test
    fun `no screening when every candidate is read anyway`() = runBlocking {
        val prompts = mutableListOf<String>()
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                if (prompt.contains("planning web research")) """["q"]""" else null
            },
            search = { _, _, _ -> listOf(ResearchSource(id = "a", title = "T", url = "https://a.example/x", domain = "a.example")) },
            read = { it.copy(text = "t") },
        ).run(Settings(), "q", maxSources = 3)
        assertFalse(prompts.any { it.contains("choosing which web search results to read") })
    }
}
