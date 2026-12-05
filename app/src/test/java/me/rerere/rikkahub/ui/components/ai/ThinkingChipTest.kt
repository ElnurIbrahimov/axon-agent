package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.core.ReasoningLevel
import org.junit.Assert.assertEquals
import org.junit.Test

/** The reasoning slider shows the level under the finger while dragging, not only after release. */
class ThinkingChipTest {

    @Test
    fun `the level shown follows the slider position`() {
        val levels = listOf(ReasoningLevel.OFF, ReasoningLevel.LOW, ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)
        assertEquals(ReasoningLevel.MEDIUM, levelAtSlider(levels, 1.6f))
        assertEquals(ReasoningLevel.OFF, levelAtSlider(levels, -2f))
        assertEquals(ReasoningLevel.HIGH, levelAtSlider(levels, 9f))
    }
}
