package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Black mode turned only the page black: the sidebar, sheets, composer and bubbles use the
 * surface containers and stayed blue-grey.
 */
class AmoledSchemeTest {

    private val base = darkColorScheme(
        primary = Color(0xFFA8C7FA),
        surfaceContainerLow = Color(0xFF1A1B20),
        surfaceContainer = Color(0xFF1E1F25),
        surfaceContainerHigh = Color(0xFF282A2F),
        surfaceContainerHighest = Color(0xFF33353A),
    )

    @Test
    fun `panels that sit on the page are pure black`() {
        val amoled = base.toAmoled()
        listOf(amoled.background, amoled.surface, amoled.surfaceContainerLowest, amoled.surfaceContainerLow)
            .forEach { assertEquals(Color.Black, it) }
    }

    @Test
    fun `raised surfaces stay near-black, neutral and in order`() {
        val amoled = base.toAmoled()
        val ramp = listOf(
            amoled.surfaceContainerLow,
            amoled.surfaceContainer,
            amoled.surfaceContainerHigh,
            amoled.surfaceContainerHighest,
        )
        ramp.zipWithNext().forEach { (lower, higher) -> assertTrue(higher.luminance() > lower.luminance()) }
        ramp.forEach { c ->
            assertTrue("near-black: $c", c.luminance() < 0.02f)
            assertTrue("neutral (no blue cast): $c", c.blue - c.red < 0.02f)
        }
    }

    @Test
    fun `accents are kept`() {
        assertEquals(base.primary, base.toAmoled().primary)
    }
}
