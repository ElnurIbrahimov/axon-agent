package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A run never searches the same thing twice; a round that can only repeat itself ends. */
class ResearchQueryRepeatTest {

    @Test
    fun `repeats are dropped whatever their case, word order or filler words`() {
        val tried = listOf("battery pack price 2024")
        assertEquals(
            listOf("battery pack price 2024 overstated"),
            freshQueries(
                listOf(
                    "Battery pack price 2024",
                    "2024 battery pack price",
                    "the battery pack price for 2024",
                    "battery pack price 2024 overstated",
                ),
                tried,
            ),
        )
    }

    @Test
    fun `a new angle is kept, and a candidate repeating one kept just before is not`() {
        assertEquals(
            listOf("lfp cycle life", "sodium ion cost"),
            freshQueries(listOf("lfp cycle life", "LFP cycle life", "sodium ion cost"), emptyList()),
        )
    }

    @Test
    fun `short queries with no content words only count as repeats when identical`() {
        assertEquals(listOf("to be"), freshQueries(listOf("to be", "TO BE"), listOf("or not")))
    }

    @Test
    fun `follow-up prompts list what was already searched`() {
        val claim = ResearchClaim(id = "C1", text = "Pack prices fell in 2024", importance = 3, status = CLAIM_SINGLE_SOURCE)
        val prompt = claimQueriesPrompt("battery pack price", listOf(claim), tried = listOf("battery pack price", "lfp cost"))
        assertTrue(prompt, prompt.contains("Already searched (do not repeat; try a different angle): battery pack price | lfp cost"))
        assertTrue("no list when nothing was searched", !claimQueriesPrompt("q", listOf(claim)).contains("Already searched"))
    }

    @Test
    fun `the team plan does not give two areas the same search`() {
        val raw = """[
            {"area":"Prices","kind":"general","queries":["battery pack price 2024","cell price trend"]},
            {"area":"Costs","kind":"general","queries":["2024 battery pack price","factory cost per kWh"]}
        ]"""
        val areas = parseTeamPlan(raw, workers = 2)
        assertEquals(listOf("battery pack price 2024", "cell price trend"), areas[0].queries)
        assertEquals(listOf("factory cost per kWh"), areas[1].queries)
    }

    @Test
    fun `a follow-up round that only repeats an earlier search ends without searching`() = runBlocking {
        val queries = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")
        val page = "The pack price fell to 152 dollars per kWh in 2024, the survey found."
        DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                prompts += prompt
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") ->
                        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Pack prices fell to 152 USD/kWh in 2024."}]}"""
                    prompt.contains("key claims that answer") ->
                        """{"claims":[{"text":"Pack prices fell to 152 USD/kWh in 2024","importance":3,"support":["F1"]}]}"""
                    // The lead can only think of the search that already ran.
                    prompt.contains("weakly supported claims") ->
                        """{"searches":[{"claim":"C1","query":"Battery pack price","stance":"confirm"}]}"""
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
            search = { _, query, _ -> queries += query; listOf(found) },
            read = { it.copy(text = page) },
        ).run(Settings(), "battery pack price per kWh", gapRounds = 2)

        assertEquals("the repeat was never searched", listOf("battery pack price"), queries)
        val followUpPrompt = prompts.first { it.contains("weakly supported claims") }
        assertTrue(followUpPrompt, followUpPrompt.contains("Already searched (do not repeat; try a different angle): battery pack price"))
        assertEquals("the round ended instead of asking again", 1, prompts.count { it.contains("weakly supported claims") })
    }
}
