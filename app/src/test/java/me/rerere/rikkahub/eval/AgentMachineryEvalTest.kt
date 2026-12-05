package me.rerere.rikkahub.eval

import me.rerere.rikkahub.data.ai.PlanningPass
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.ui.pages.chat.TtsSentenceStreamer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - offline machinery evals.
 *
 * Canned model outputs collected from real sessions run through the round's parsers, so
 * robustness is pinned without any network. (The live quality runner lives at
 * tools/evals/run_evals.py; this class is the in-gate counterpart.)
 */
class AgentMachineryEvalTest {

    @Test
    fun `planner parses ten canned real-world outputs`() {
        val fixtures = listOf(
            "1. Search the web for current prices\n2. Summarize the top results" to 2,
            "```\n1. Alpha\n2. Beta\n3. Gamma\n```" to 3,
            "Plan:\n- Step one\n- Step two" to 2,
            "NO_PLAN" to 0,
            "**NO_PLAN**." to 0,
            "" to 0,
            "抱歉，这是一个简单的问题。" to 1,
            "1. s1\n2. s2\n3. s3\n4. s4\n5. s5\n6. s6\n7. s7" to 6,
            "1) Alpha\n2) Beta" to 2,
            "• One\n• Two" to 2,
        )
        for ((raw, expected) in fixtures) {
            val got = PlanningPass.parsePlan(raw)?.size ?: 0
            assertEquals("for: $raw", expected, got)
        }
    }

    @Test
    fun `reflection parses canned outputs`() {
        fun label(raw: String): String = when (ReflectionPolicy.parse(raw)) {
            is ReflectionPolicy.Outcome.GiveUp -> "giveup"
            is ReflectionPolicy.Outcome.Guidance -> "guidance"
            ReflectionPolicy.Outcome.None -> "none"
        }
        val fixtures = listOf(
            "GIVE_UP: The site is behind a captcha." to "giveup",
            "give up: nothing else to try" to "giveup",
            "**GIVE_UP**: blocked" to "giveup",
            "GUIDANCE: Try the API endpoint instead.\nVerify the response." to "guidance",
            "GUIDANCE:" to "none",
            "No idea" to "none",
            "" to "none",
            "```\nGIVE_UP: nope\n```" to "giveup",
        )
        for ((raw, expected) in fixtures) {
            assertEquals("for: $raw", expected, label(raw))
        }
    }

    @Test
    fun `streamer replays a canned transcript without dropping prose`() {
        val chunks = listOf(
            "Sure, here is the plan. ",
            "First, we search.\n",
            "```js\ncode();\n```\n",
            "Then we summarize.",
        )
        val streamer = TtsSentenceStreamer()
        val spoken = ArrayList<String>()
        chunks.forEach { spoken += streamer.feedDelta(it) }
        spoken += streamer.finish()
        val joined = spoken.joinToString(" ")
        assertTrue(joined.contains("here is the plan"))
        assertTrue(joined.contains("First, we search"))
        assertTrue(joined.contains("Then we summarize"))
        assertFalse(joined.contains("code()"))
    }
}
