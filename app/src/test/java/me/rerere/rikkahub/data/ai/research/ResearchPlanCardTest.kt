package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R3.3 - the plan a deep run shows before it starts. */
class ResearchPlanCardTest {

    @Test
    fun `a fenced plan is read, capped and cleaned`() {
        val raw = "```json\n{\"sub_questions\":[\"a\",\" b \",\"a\",\"c\",\"d\",\"e\",\"f\",\"g\"],\"questions\":[\"Which country?\",\"\",\"Budget?\",\"Year?\",\"Size?\"]}\n```"
        val plan = parsePlanPreview(raw)!!
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), plan.subQuestions)
        assertEquals(listOf("Which country?", "Budget?", "Year?"), plan.questions)
    }

    @Test
    fun `no sub-questions means no plan`() {
        assertNull(parsePlanPreview("""{"sub_questions":[],"questions":["x?"]}"""))
        assertNull(parsePlanPreview("not json"))
        assertNull(parsePlanPreview(null))
    }

    private val plan = ResearchPlanPreview(listOf("costs", "efficiency"), listOf("Which country?", "New build or retrofit?"))

    @Test
    fun `an untouched plan with no answers adds no notes`() {
        assertNull(planNotes(plan, listOf("costs", "efficiency", ""), listOf("", " ")))
    }

    @Test
    fun `an edited plan and answers become the run's notes`() {
        val notes = planNotes(plan, listOf("costs", "noise levels"), listOf("Germany", ""))!!
        assertTrue(notes.contains("Cover these sub-questions:\n- costs\n- noise levels"))
        assertTrue(notes.contains("Which country? Germany"))
        assertTrue(!notes.contains("New build"))
    }
}
