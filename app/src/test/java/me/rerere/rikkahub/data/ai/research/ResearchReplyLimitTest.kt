package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Thinking models spend the reply allowance on reasoning before answering. With a 512-token plan
 * call the sub-question JSON was cut off, and with a 4,096-token report call the report came back
 * empty (measured on deepseek-flash: 4,096 reasoning tokens, 0 answer characters). Every call must
 * leave room for reasoning plus the answer.
 */
class ResearchReplyLimitTest {

    @Test
    fun `plan, gap and report calls leave room for reasoning`() = runBlocking {
        val limits = mutableMapOf<String, Int>()
        val engine = DeepResearchEngine(
            complete = { _, prompt, _, maxTokens ->
                when {
                    prompt.contains("planning web research") -> { limits["plan"] = maxTokens; """["q"]""" }
                    prompt.contains("sufficient to answer") -> { limits["gap"] = maxTokens; "NONE" }
                    prompt.contains("cited research report") -> { limits["report"] = maxTokens; "## Answer\nOk." }
                    else -> null
                }
            },
            search = { _, _, _ -> listOf(ResearchSource("s1abcd", "T", "https://a.example/", "a.example")) },
            read = { it.copy(text = "Some page text about the topic.") },
        )
        engine.run(Settings(), "question")
        assertTrue("plan ${limits["plan"]}", (limits["plan"] ?: 0) >= 4_096)
        assertTrue("gap ${limits["gap"]}", (limits["gap"] ?: 0) >= 4_096)
        assertTrue("report ${limits["report"]}", (limits["report"] ?: 0) >= 16_384)
    }

    /**
     * Measured on deepseek-flash (2026-11-10): a small answer check spent 4,010 of 4,096 tokens on
     * reasoning and was cut off mid-JSON, so the check silently did nothing in 15 of 20 bench runs;
     * a 10-result screen spent 3,314; the claim graph came back in only 6-8 of 17 runs with facts.
     */
    @Test
    fun `the claim graph, follow-ups, screen, answer check and requirement check leave room for reasoning`() = runBlocking {
        val limits = mutableMapOf<String, Int>()
        val many = (1..12).map { ResearchSource("s%05d".format(it), "Title $it", "https://site$it.example/", "site$it.example") }
        val engine = DeepResearchEngine(
            complete = { _, prompt, _, maxTokens ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("choosing which web search results to read") -> { limits["screen"] = maxTokens; "[1]" }
                    prompt.contains("extracting evidence") ->
                        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Pack prices fell to 152 USD/kWh in 2024."}]}"""
                    prompt.contains("key claims that answer") -> {
                        limits["claims"] = maxTokens
                        """{"claims":[{"text":"Pack prices fell to 152 USD/kWh in 2024","importance":3,"support":["F1"]}]}"""
                    }
                    prompt.contains("weakly supported claims") -> { limits["followUps"] = maxTokens; null }
                    prompt.contains("from checked evidence") -> "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone."
                    prompt.contains("Check each claim") -> "1|S"
                    prompt.contains("checking a research answer") -> { limits["answer"] = maxTokens; null }
                    prompt.contains("checking a report against the user's requirements") -> { limits["requirements"] = maxTokens; null }
                    else -> null
                }
            },
            search = { _, _, _ -> many },
            // One page backs the claim, so it stays single-source and earns a follow-up search.
            read = {
                it.copy(text = if (it.id == "s00001") "The pack price fell to 152 dollars per kWh in 2024, the survey found." else "Unrelated notes on gardening.")
            },
        )
        engine.run(Settings(), "battery pack price per kWh", maxSources = 3, instructions = "As a table.")
        listOf("screen", "claims", "followUps").forEach { step ->
            assertTrue("$step ${limits[step]}", (limits[step] ?: 0) >= 12_288)
        }
        listOf("answer", "requirements").forEach { step ->
            assertTrue("$step ${limits[step]}", (limits[step] ?: 0) >= 16_384)
        }
    }
}
