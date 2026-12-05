package me.rerere.rikkahub.ui.theme

import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import org.junit.Assert.assertTrue
import org.junit.Test

/** The composer's Stop square is ink on the raised disc, readable in light and dark (white was 1.2:1 on light). */
class StopButtonContrastTest {

    @Test
    fun `the stop square reads on its raised disc in both modes`() {
        listOf(false to ClaySurfacesLight, true to ClaySurfacesDark).forEach { (dark, surfaces) ->
            val ink = ClayThemePreset.getColorScheme(dark = dark).onSurface
            val ratio = textContrastRatio(ink, surfaces.raised)
            assertTrue("dark=$dark: stop is $ratio:1, needs 3:1", ratio >= 3.0)
        }
    }
}
