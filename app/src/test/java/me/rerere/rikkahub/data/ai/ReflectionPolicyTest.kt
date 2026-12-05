package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - reflection policy contract: which force-ends get a reflection, and the
 * parser must be lenient about formatting while never inventing guidance.
 */
class ReflectionPolicyTest {

    @Test
    fun `reflects on max_steps and loop_guard only`() {
        assertTrue(ReflectionPolicy.shouldReflect("max_steps", enabled = true, depth = 0))
        assertTrue(ReflectionPolicy.shouldReflect("loop_guard", enabled = true, depth = 0))
        // dig 02 #8 - a turn whose tools all failed is reflectable.
        assertTrue(ReflectionPolicy.shouldReflect("tool_errors", enabled = true, depth = 0))
        assertFalse(ReflectionPolicy.shouldReflect("turn_budget", enabled = true, depth = 0))
        assertFalse(ReflectionPolicy.shouldReflect(null, enabled = true, depth = 0))
        assertFalse(ReflectionPolicy.shouldReflect("max_steps", enabled = false, depth = 0))
        assertFalse(ReflectionPolicy.shouldReflect("max_steps", enabled = true, depth = 1))
    }

    @Test
    fun `parse give up in common shapes`() {
        assertEquals(
            ReflectionPolicy.Outcome.GiveUp("the site is unreachable"),
            ReflectionPolicy.parse("GIVE_UP: the site is unreachable"),
        )
        assertEquals(
            ReflectionPolicy.Outcome.GiveUp("no more options"),
            ReflectionPolicy.parse("give up: no more options"),
        )
        assertEquals(
            ReflectionPolicy.Outcome.GiveUp("blocked by captcha"),
            ReflectionPolicy.parse("**GIVE_UP**: blocked by captcha"),
        )
    }

    @Test
    fun `parse give up keeps only the first line`() {
        assertEquals(
            ReflectionPolicy.Outcome.GiveUp("one"),
            ReflectionPolicy.parse("GIVE_UP: one\nsecond line ignored"),
        )
    }

    @Test
    fun `parse guidance with body`() {
        assertEquals(
            ReflectionPolicy.Outcome.Guidance("Try the API endpoint instead. Then verify the response."),
            ReflectionPolicy.parse("GUIDANCE: Try the API endpoint instead. Then verify the response."),
        )
        assertEquals(
            ReflectionPolicy.Outcome.Guidance("line one\nline two"),
            ReflectionPolicy.parse("GUIDANCE: line one\nline two"),
        )
    }

    @Test
    fun `empty guidance is none`() {
        assertEquals(ReflectionPolicy.Outcome.None, ReflectionPolicy.parse("GUIDANCE:"))
        assertEquals(ReflectionPolicy.Outcome.None, ReflectionPolicy.parse("GUIDANCE:   "))
    }

    @Test
    fun `empty and garbage are none`() {
        assertEquals(ReflectionPolicy.Outcome.None, ReflectionPolicy.parse(""))
        assertEquals(ReflectionPolicy.Outcome.None, ReflectionPolicy.parse("   \n  "))
        assertEquals(ReflectionPolicy.Outcome.None, ReflectionPolicy.parse("I think you should retry."))
    }

    @Test
    fun `fences are stripped`() {
        assertEquals(
            ReflectionPolicy.Outcome.GiveUp("nope"),
            ReflectionPolicy.parse("```\nGIVE_UP: nope\n```"),
        )
    }

    @Test
    fun `note and reason are truncated`() {
        val note = ReflectionPolicy.parse("GUIDANCE: " + "a".repeat(1000))
        assertTrue(note is ReflectionPolicy.Outcome.Guidance)
        assertEquals(
            ReflectionPolicy.MAX_NOTE_CHARS,
            (note as ReflectionPolicy.Outcome.Guidance).note.length,
        )
        val reason = ReflectionPolicy.parse("GIVE_UP: " + "b".repeat(500))
        assertTrue(reason is ReflectionPolicy.Outcome.GiveUp)
        assertEquals(
            ReflectionPolicy.MAX_REASON_CHARS,
            (reason as ReflectionPolicy.Outcome.GiveUp).reason.length,
        )
    }

    @Test
    fun `prompt carries stop reason tools and bounds`() {
        val prompt = ReflectionPolicy.buildPrompt(
            userText = "u".repeat(5000),
            lastAssistantText = "l".repeat(5000),
            toolSummary = "web_search, read_url",
            stopReason = "max_steps",
        )
        assertFalse(prompt.contains("u".repeat(1501)))
        assertFalse(prompt.contains("l".repeat(1001)))
        assertTrue(prompt.contains("web_search, read_url"))
        assertTrue(prompt.contains("tool-step budget"))
        assertTrue(prompt.contains("GIVE_UP"))
        assertTrue(prompt.contains("GUIDANCE"))
    }

    @Test
    fun `empty tool summary reads as none`() {
        val prompt = ReflectionPolicy.buildPrompt(
            userText = "do the thing",
            lastAssistantText = "tried",
            toolSummary = "",
            stopReason = "loop_guard",
        )
        assertTrue(prompt.contains("Tools the agent used this turn: none"))
    }

    @Test
    fun `retry budget constant is pinned`() {
        assertEquals(12, ReflectionPolicy.REFLECTION_MAX_EXTRA_STEPS)
    }
}
