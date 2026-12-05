package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - planning pass contract: gates, prompt bounds, parser robustness.
 * The parser must be lenient about model output shapes but never invent a plan.
 */
class PlanningPassTest {

    private val twelveWords = "please research the latest models and write a full comparison report today"

    // ---- gates ----

    @Test
    fun `long task turn plans by default`() {
        assertTrue(
            PlanningPass.shouldPlan(twelveWords, isReasoning = false, enabled = true, isHeadless = false)
        )
    }

    @Test
    fun `setting off blocks planning`() {
        assertFalse(
            PlanningPass.shouldPlan(twelveWords, isReasoning = false, enabled = false, isHeadless = false)
        )
    }

    @Test
    fun `headless runs never plan`() {
        assertFalse(
            PlanningPass.shouldPlan(twelveWords, isReasoning = false, enabled = true, isHeadless = true)
        )
    }

    @Test
    fun `reasoning models skip planning`() {
        assertFalse(
            PlanningPass.shouldPlan(twelveWords, isReasoning = true, enabled = true, isHeadless = false)
        )
    }

    @Test
    fun `short conversational turns do not plan`() {
        assertFalse(PlanningPass.isTaskShaped("hey how are you doing today"))
        assertFalse(PlanningPass.isTaskShaped("what is the capital of France"))
    }

    @Test
    fun `word gate boundary`() {
        val tenWords = "research the latest local models and write a short report"
        assertFalse(PlanningPass.isTaskShaped(tenWords))
        assertTrue(PlanningPass.isTaskShaped(twelveWords))
    }

    @Test
    fun `cjk and hangul text is task shaped by character count`() {
        assertFalse(PlanningPass.isTaskShaped("任".repeat(20)))
        assertTrue(PlanningPass.isTaskShaped("任".repeat(24)))
        assertTrue(PlanningPass.isTaskShaped("가".repeat(30)))
        assertTrue(PlanningPass.isTaskShaped("こんにちは".repeat(8))) // 40 kana chars
    }

    @Test
    fun `blank text never plans`() {
        assertFalse(PlanningPass.isTaskShaped(""))
        assertFalse(PlanningPass.isTaskShaped("   \n  "))
    }

    // ---- prompt ----

    @Test
    fun `prompt bounds user text and tool list`() {
        val longText = "x".repeat(5000)
        val manyTools = (1..60).map { "tool_$it" }
        val prompt = PlanningPass.buildPrompt(longText, manyTools)
        assertFalse("user text must be truncated to the cap", prompt.contains("x".repeat(2001)))
        assertTrue(prompt.contains("x".repeat(2000)))
        assertTrue(prompt.contains("tool_40"))
        assertFalse(prompt.contains("tool_41"))
        assertTrue(prompt.contains(PlanningPass.NO_PLAN))
        assertTrue(prompt.contains("User request:"))
    }

    // ---- parser ----

    @Test
    fun `parse numbered steps`() {
        val steps = PlanningPass.parsePlan("1. Search the web for current prices\n2. Compare the top three results")
        assertEquals(listOf("Search the web for current prices", "Compare the top three results"), steps)
    }

    @Test
    fun `parse bullet and dash and dot forms`() {
        assertEquals(
            listOf("first thing", "second thing", "third thing"),
            PlanningPass.parsePlan("- first thing\n* second thing\n• third thing"),
        )
        assertEquals(
            listOf("alpha", "beta"),
            PlanningPass.parsePlan("1) alpha\n2) beta"),
        )
        assertEquals(
            listOf("alpha", "beta"),
            PlanningPass.parsePlan("1: alpha\n2: beta"),
        )
    }

    @Test
    fun `parse strips code fences`() {
        val steps = PlanningPass.parsePlan("```\n1. Do the thing\n2. Verify the thing\n```")
        assertEquals(listOf("Do the thing", "Verify the thing"), steps)
    }

    @Test
    fun `no plan sentinel returns null in all common shapes`() {
        assertNull(PlanningPass.parsePlan("NO_PLAN"))
        assertNull(PlanningPass.parsePlan("no_plan."))
        assertNull(PlanningPass.parsePlan("**NO_PLAN**"))
        assertNull(PlanningPass.parsePlan("NO_PLAN\n(the request is a simple greeting)"))
    }

    @Test
    fun `leading header line is dropped`() {
        val steps = PlanningPass.parsePlan("Plan:\n1. Step one\n2. Step two")
        assertEquals(listOf("Step one", "Step two"), steps)
    }

    @Test
    fun `steps are capped and truncated`() {
        val eight = (1..8).joinToString("\n") { "$it. step number $it" }
        assertEquals(6, PlanningPass.parsePlan(eight)?.size)
        val longStep = "1. " + "a".repeat(300)
        assertEquals(160, PlanningPass.parsePlan(longStep)?.first()?.length)
    }

    @Test
    fun `empty and degenerate outputs return null`() {
        assertNull(PlanningPass.parsePlan(""))
        assertNull(PlanningPass.parsePlan("   "))
        assertNull(PlanningPass.parsePlan("```\n```"))
        assertNull(PlanningPass.parsePlan("1.\n2."))
        assertNull(PlanningPass.parsePlan("1. a"))
    }

    @Test
    fun `blank lines between steps are ignored`() {
        val steps = PlanningPass.parsePlan("1. first\n\n2. second\n\n\n3. third")
        assertEquals(listOf("first", "second", "third"), steps)
    }
}
