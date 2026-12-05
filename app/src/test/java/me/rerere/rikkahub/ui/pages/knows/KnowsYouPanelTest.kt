package me.rerere.rikkahub.ui.pages.knows

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** "How well Axon knows you" as an instrument panel: the hero score, the plot points, the habit deck. */
class KnowsYouPanelTest {

    private fun area(name: String, score: Int?, n: Int) =
        AreaRow(area = name, scorePct = score, n = n, learning = n < LEARNING_BELOW, verdict = null)

    @Test
    fun `the hero score weighs each area by its guesses`() {
        assertEquals(70, overallScorePct(listOf(area("work", 80, 30), area("people", 40, 10))))
        // An area with no score yet does not pull the hero down.
        assertEquals(80, overallScorePct(listOf(area("work", 80, 30), area("places", null, 0))))
        assertNull(overallScorePct(emptyList()))
        assertNull(overallScorePct(listOf(area("places", null, 0))))
    }

    @Test
    fun `a reliability bin plots at the middle of its range`() {
        val point = ReliabilityRow(loPct = 70, hiPct = 80, rightPct = 74, n = 23).toPoint()
        assertEquals(0.75f, point.sure, 0.0001f)
        assertEquals(0.74f, point.right, 0.0001f)
        assertEquals(23, point.n)
    }

    private fun habit(id: Int) = HabitRow(memoryId = id, text = "habit $id", k = 8, n = 10)

    @Test
    fun `the habit deck drops answered habits and puts skipped ones at the back in skip order`() {
        val habits = listOf(habit(1), habit(2), habit(3), habit(4))
        assertEquals(listOf(1, 2, 3, 4), habitDeckOrder(habits, noted = emptySet(), skipped = emptyList()).map { it.memoryId })
        assertEquals(listOf(3, 4), habitDeckOrder(habits, noted = setOf(1, 2), skipped = emptyList()).map { it.memoryId })
        assertEquals(
            listOf(3, 4, 2, 1),
            habitDeckOrder(habits, noted = emptySet(), skipped = listOf(2, 1)).map { it.memoryId },
        )
        assertEquals(emptyList<Int>(), habitDeckOrder(habits, noted = setOf(1, 2, 3, 4), skipped = listOf(1)).map { it.memoryId })
    }
}
