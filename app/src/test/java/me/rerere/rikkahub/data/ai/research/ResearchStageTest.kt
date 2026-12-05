package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F2 - every research call says which step it serves, and the step decides whether the model
 * thinks: only the planner reasons (owner's choice); extraction and the sentence check never do.
 */
class ResearchStageTest {

    private val page = "Intro.\n\nThe pack price fell to 152 dollars per kWh in 2024, the survey found.\n\nEnd."
    private val found = ResearchSource(id = "aa11aa", title = "Battery survey", url = "https://a.example/survey", domain = "a.example")
    private val facts =
        """{"facts":[{"passage":"P1","quote":"fell to 152 dollars per kWh in 2024","fact":"Battery pack prices fell to 152 USD/kWh in 2024."}]}"""

    @Test
    fun `thinking steps and mechanical steps`() {
        // Owner's choice (2026-11-21, after a paired replay): planning and writing think; the checks run fast.
        assertEquals(ReasoningLevel.HIGH, ResearchStage.WRITE.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.WRITE_PLAIN.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.GAP.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.ANSWER_CHECK.reasoningLevel)
        assertEquals(ReasoningLevel.HIGH, ResearchStage.PLAN.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.EXTRACT.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.CLAIM_CHECK.reasoningLevel)
        assertEquals(ReasoningLevel.OFF, ResearchStage.SCREEN.reasoningLevel)
    }

    @Test
    fun `a run tags each call with the step it serves`() = runBlocking {
        val seen = mutableListOf<Pair<ResearchStage, String>>()
        val engine = DeepResearchEngine(
            complete = { _, _, _, _ -> error("the staged seam must be used when it is set") },
            search = { _, _, _ -> listOf(found) },
            read = { it.copy(text = page) },
            completeStaged = { _, prompt, _, _, _, stage ->
                seen += stage to prompt
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> facts
                    prompt.contains("sufficient to answer") -> "NONE"
                    prompt.contains("from checked evidence") ->
                        "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
        )
        val result = engine.run(Settings(), "battery pack price per kWh")
        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        fun stageOf(marker: String) = seen.filter { it.second.contains(marker) }.map { it.first }.toSet()
        assertEquals(setOf(ResearchStage.PLAN), stageOf("planning web research"))
        assertEquals(setOf(ResearchStage.EXTRACT), stageOf("extracting evidence"))
        assertEquals(setOf(ResearchStage.WRITE), stageOf("from checked evidence"))
        assertEquals(setOf(ResearchStage.CLAIM_CHECK), stageOf("Check each claim"))
        assertTrue(seen.isNotEmpty())
    }

    @Test
    fun `a thinking writer that gives nothing is followed by the same prompt written straight`() = runBlocking {
        val writes = mutableListOf<ResearchStage>()
        val engine = DeepResearchEngine(
            complete = { _, _, _, _ -> error("the staged seam must be used when it is set") },
            search = { _, _, _ -> listOf(found) },
            read = { it.copy(text = page) },
            completeStaged = { _, prompt, _, _, _, stage ->
                when {
                    prompt.contains("planning web research") -> """["battery pack price"]"""
                    prompt.contains("extracting evidence") -> facts
                    prompt.contains("sufficient to answer") -> "NONE"
                    prompt.contains("from checked evidence") -> {
                        writes += stage
                        if (stage == ResearchStage.WRITE) {
                            null
                        } else {
                            "## Answer\nPack prices fell to 152 USD/kWh in 2024 [F1].\n\n## Open questions\nNone.\n\n## Follow-ups\n- Next?"
                        }
                    }
                    prompt.contains("Check each claim") -> "1|S"
                    else -> null
                }
            },
        )
        val result = engine.run(Settings(), "battery pack price per kWh")
        assertEquals(ResearchResult.STATUS_SUCCEEDED, result.status)
        assertEquals(listOf(ResearchStage.WRITE, ResearchStage.WRITE_PLAIN), writes.take(2))
    }
}
