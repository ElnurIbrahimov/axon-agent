package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** R9 - a follow-up question is answered from an earlier run's saved evidence, with no new search. */
class ResearchFollowUpTest {

    private val saved = listOf(
        ResearchSource(
            id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example",
            text = "The pack price fell to 152 dollars per kWh in 2024, the survey found.",
            quotes = listOf("fell to 152 dollars per kWh in 2024"),
        ),
        ResearchSource(
            id = "bb22bb", title = "Car report", url = "https://b.example/cars", domain = "b.example",
            text = "Car packs cost 140 dollars per kWh in 2024.",
            quotes = listOf("Car packs cost 140 dollars per kWh", ""),
        ),
        ResearchSource(id = "cc33cc", title = "Unread", url = "https://c.example/x", domain = "c.example"),
    )

    @Test
    fun `the saved quotes become the fact table`() {
        val facts = savedEvidenceFacts(saved)
        assertEquals(listOf("F1", "F2"), facts.map { it.id })
        assertEquals(listOf("aa11aa", "bb22bb"), facts.map { it.sourceId })
        assertEquals("Car packs cost 140 dollars per kWh", facts[1].quote)
    }

    @Test
    fun `a follow-up is written and checked from the saved evidence without searching`() = runBlocking {
        val searches = AtomicInteger(0)
        val prompts = mutableListOf<String>()
        val result = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                when {
                    prompt.contains("from checked evidence") -> "## Answer\nCar packs were cheaper than the average pack in 2024 [F1][F2].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, _, _ -> searches.incrementAndGet(); emptyList() },
            read = { it },
        ).answerFromEvidence(Settings(), "Were car packs cheaper than the average?", saved)

        assertEquals(0, searches.get())
        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        assertTrue(result.reportMd, result.reportMd.contains("Car packs were cheaper"))
        assertTrue(prompts.first { it.contains("from checked evidence") }.contains("Car packs cost 140 dollars per kWh"))
    }

    @Test
    fun `a run with no saved quotes says so instead of inventing an answer`() = runBlocking {
        val result = DeepResearchEngine(complete = { _, _, _, _ -> "## Answer\nMade up." }, search = { _, _, _ -> emptyList() }, read = { it })
            .answerFromEvidence(Settings(), "Anything?", listOf(saved[2]))
        assertEquals(ResearchResult.STATUS_FAILED, result.status)
        assertEquals("no_saved_evidence", result.error)
    }
}
