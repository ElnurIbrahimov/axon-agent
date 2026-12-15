package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import me.rerere.rikkahub.ui.theme.presets.LivingPaperDark
import me.rerere.rikkahub.ui.theme.presets.LivingPaperLight
import me.rerere.rikkahub.ui.theme.presets.livingPaper
import me.rerere.rikkahub.ui.theme.presets.livingPaperLooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** The Clay paper follows the day, creeps rather than steps, and every text pair keeps 4.5:1 at every hour. */
class LivingPaperTest {

    private fun scheme(dark: Boolean) = ClayThemePreset.getColorScheme(dark)
    private fun surfaces(dark: Boolean) = if (dark) ClaySurfacesDark else ClaySurfacesLight

    private fun assertAtLeast(minimum: Double, fg: Color, bg: Color, pair: String) {
        val ratio = textContrastRatio(fg, bg)
        assertTrue("$pair is $ratio:1, needs $minimum:1", ratio >= minimum)
    }

    /** Every pair that sits on the page, checked on [paper]. */
    private fun assertPairsOnPaper(s: ColorScheme, a: AppSurfaces, paper: Color, label: String) {
        val p = s.withPaper(paper)
        assertAtLeast(4.5, p.onSurface, p.background, "$label on-surface/paper")
        assertAtLeast(4.5, p.onBackground, p.background, "$label on-background/paper")
        assertAtLeast(4.5, p.onSurfaceVariant, p.background, "$label secondary/paper")
        assertAtLeast(4.5, p.secondary, p.background, "$label secondary slot/paper")
        assertAtLeast(4.5, a.onAccentContainer, p.background, "$label soft accent/paper")
        assertAtLeast(4.5, a.success, p.background, "$label success/paper")
        assertAtLeast(4.5, a.warning, p.background, "$label warning/paper")
        assertAtLeast(4.5, p.error, p.background, "$label error/paper")
        assertAtLeast(3.0, p.primary, p.background, "$label terracotta/paper")
        // The surfaces that sit on the paper keep theirs (they do not move with it).
        assertAtLeast(4.5, p.onSurface, a.card, "$label on-surface/card")
        assertAtLeast(4.5, p.onSurfaceVariant, a.raised, "$label secondary/raised")
    }

    @Test
    fun `every look of the paper keeps every pair at 4_5 to 1`() {
        listOf(false, true).forEach { dark ->
            livingPaperLooks(dark).forEachIndexed { index, paper ->
                assertPairsOnPaper(scheme(dark), surfaces(dark), paper, "${if (dark) "dark" else "light"} look $index")
            }
        }
    }

    @Test
    fun `every five minutes of the day keeps every pair, in both modes`() {
        listOf(false, true).forEach { dark ->
            for (minute in 0 until 24 * 60 step 5) {
                assertPairsOnPaper(scheme(dark), surfaces(dark), livingPaper(minute, dark), "dark=$dark at $minute")
            }
        }
    }

    @Test
    fun `noon is Clay's own paper and the night holds until dawn`() {
        assertEquals(Color(0xFFF4F1EA), livingPaper(13 * 60, dark = false))
        assertEquals(Color(0xFF151515), livingPaper(13 * 60, dark = true))
        listOf(false, true).forEach { dark ->
            val night = livingPaper(23 * 60, dark)
            assertEquals(night, livingPaper(0, dark))
            assertEquals(night, livingPaper(3 * 60, dark))
            assertNotEquals("morning differs from night", night, livingPaper(7 * 60 + 30, dark))
        }
    }

    @Test
    fun `the paper creeps, five minutes never move a channel by more than a shade`() {
        listOf(false, true).forEach { dark ->
            for (minute in 0 until 24 * 60 step 5) {
                val a = livingPaper(minute, dark)
                val b = livingPaper(minute + 5, dark)
                val step = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))
                assertTrue("dark=$dark $minute -> ${minute + 5} moved $step", step <= 2f / 255f)
            }
        }
    }

    @Test
    fun `morning is brighter and night warmer than noon in light`() {
        val morning = livingPaper(7 * 60 + 30, dark = false)
        val noon = livingPaper(13 * 60, dark = false)
        val night = livingPaper(23 * 60, dark = false)
        assertTrue(relativeLuminanceOf(morning) > relativeLuminanceOf(noon))
        assertTrue(relativeLuminanceOf(night) < relativeLuminanceOf(noon))
        // Warmer: red leads blue by more.
        assertTrue(night.red - night.blue > noon.red - noon.blue)
    }

    @Test
    fun `the keyframes run forward through one day`() {
        listOf(LivingPaperLight, LivingPaperDark).forEach { frames ->
            assertEquals(frames.sortedBy { it.minute }, frames)
            assertTrue(frames.all { it.minute in 0 until 24 * 60 })
        }
    }

    @Test
    fun `the theme recomposes at most every five minutes`() {
        assertEquals(10 * 60 + 5, paperMinuteOf(10, 5))
        assertEquals(10 * 60 + 5, paperMinuteOf(10, 9))
        assertEquals(10 * 60 + 10, paperMinuteOf(10, 10))
        assertEquals(0, paperMinuteOf(0, 4))
    }

    @Test
    fun `the paper holds still while a reply streams, then takes the clock's colour`() {
        val latch = PaperLatch()
        val morning = livingPaper(7 * 60, dark = false)
        val later = livingPaper(8 * 60, dark = false)
        assertNotEquals(morning, later)

        assertEquals(morning, latch.paper(morning, holding = false))
        assertEquals("held mid-reply", morning, latch.paper(later, holding = true))
        assertEquals(later, latch.paper(later, holding = false))
        // Nothing shown yet: the first paper is the clock's, held or not.
        assertEquals(later, PaperLatch().paper(later, holding = true))
    }

    @Test
    fun `a reply streaming on screen holds the paper until it lets go`() {
        val chat = Any()
        assertTrue(!PaperHold.held)
        PaperHold.hold(chat)
        assertTrue(PaperHold.held)
        PaperHold.release(chat)
        assertTrue(!PaperHold.held)
    }

    @Test
    fun `steps in a held look keep the very same colour, so the theme is not rebuilt`() {
        // The scheme is keyed on the colour: noon through the afternoon is one look.
        assertEquals(livingPaper(13 * 60, dark = false), livingPaper(13 * 60 + 5, dark = false))
    }

    @Test
    fun `living paper changes the page and nothing else`() {
        val base = scheme(dark = false)
        val paper = Color(0xFFEFE8DB)
        val moved = base.withPaper(paper)
        assertEquals(paper, moved.background)
        assertEquals(paper, moved.surface)
        assertEquals(base.surfaceContainerLowest, moved.surfaceContainerLowest)
        assertEquals(base.primary, moved.primary)
        assertEquals(base.onSurface, moved.onSurface)
    }

    private fun relativeLuminanceOf(color: Color): Double {
        fun channel(c: Float): Double = if (c <= 0.04045f) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }
}
