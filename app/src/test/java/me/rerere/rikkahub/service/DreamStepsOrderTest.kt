package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Plan 1.6 - the night's belief steps (backfill, hypercorrection probes, re-tests, make testable)
 * run in order, each on its own, and follow the automatic-memory toggle like the other steps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DreamStepsOrderTest {

    @Test
    fun `a failing belief step does not stop the next`() = runBlocking {
        val ran = mutableListOf<String>()
        val steps = beliefNightSteps(
            enabled = true,
            backfill = { ran += "belief_backfill"; error("database locked") },
            hypercorrection = { ran += "hypercorrection"; error("recall failed") },
            retest = { ran += "retest" },
            makeTestable = { ran += "make_testable" },
        )
        assertEquals(listOf("belief_backfill", "hypercorrection", "retest", "make_testable"), steps.map { it.first })

        // The same shape the worker uses: the belief steps sit between staleness and decay.
        val failed = runNightlySteps(
            listOf(
                "staleness" to { ran += "staleness" },
                *steps.toTypedArray(),
                "decay" to { ran += "decay" },
            ),
        )
        assertEquals(listOf("staleness", "belief_backfill", "hypercorrection", "retest", "make_testable", "decay"), ran)
        assertEquals(listOf("belief_backfill", "hypercorrection"), failed)
    }

    @Test
    fun `belief steps follow the automatic-memory toggle`() = runBlocking {
        val ran = mutableListOf<String>()
        val failed = runNightlySteps(
            beliefNightSteps(
                enabled = false,
                backfill = { ran += "belief_backfill" },
                hypercorrection = { ran += "hypercorrection" },
                retest = { ran += "retest" },
                makeTestable = { ran += "make_testable" },
            ),
        )
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<String>(), failed)
    }

    private fun surpriseSteps(
        ran: MutableList<String>,
        paused: Boolean = false,
        surpriseLoop: Boolean = true,
        usageSummary: Boolean = true,
        sayDo: Boolean = true,
        failing: Set<String> = emptySet(),
    ): List<Pair<String, suspend () -> Unit>> {
        fun body(name: String): suspend () -> Unit = {
            ran += name
            if (name in failing) error("$name failed")
        }
        return surpriseNightSteps(
            paused = paused,
            surpriseLoop = surpriseLoop,
            usageSummary = usageSummary,
            sayDo = sayDo,
            coverage = body("coverage"),
            usage = body("usage"),
            saydo = body("saydo"),
            behavior = body("behavior"),
            score = body("score"),
            forecast = body("forecast"),
            replay = body("replay"),
        )
    }

    @Test
    fun `plan 2-3 steps run in order and a failing one does not stop the next`() = runBlocking {
        val ran = mutableListOf<String>()
        val steps = surpriseSteps(ran, failing = setOf("coverage", "score"))
        assertEquals(listOf("coverage", "usage", "saydo", "behavior", "score", "forecast", "replay"), steps.map { it.first })

        // The worker's shape: after staleness, before the belief steps (replay feeds the re-tests).
        val failed = runNightlySteps(
            listOf(
                "staleness" to { ran += "staleness" },
                *steps.toTypedArray(),
                "belief_backfill" to { ran += "belief_backfill" },
            ),
        )
        assertEquals(
            listOf("staleness", "coverage", "usage", "saydo", "behavior", "score", "forecast", "replay", "belief_backfill"),
            ran,
        )
        assertEquals(listOf("coverage", "score"), failed)
    }

    @Test
    fun `plan 2-3 steps follow their switches and the automations pause`() = runBlocking {
        val off = mutableListOf<String>()
        runNightlySteps(surpriseSteps(off, surpriseLoop = false, usageSummary = false, sayDo = false))
        // Coverage has no switch of its own: what the logs saw is always recorded.
        assertEquals(listOf("coverage"), off)

        val sayDoOnly = mutableListOf<String>()
        runNightlySteps(surpriseSteps(sayDoOnly, surpriseLoop = false, usageSummary = false))
        assertEquals(listOf("coverage", "saydo", "behavior"), sayDoOnly)

        val loopOnly = mutableListOf<String>()
        runNightlySteps(surpriseSteps(loopOnly, usageSummary = false, sayDo = false))
        assertEquals(listOf("coverage", "score", "forecast", "replay"), loopOnly)

        val paused = mutableListOf<String>()
        val failed = runNightlySteps(surpriseSteps(paused, paused = true))
        assertEquals(emptyList<String>(), paused)
        assertEquals(emptyList<String>(), failed)
    }
}
