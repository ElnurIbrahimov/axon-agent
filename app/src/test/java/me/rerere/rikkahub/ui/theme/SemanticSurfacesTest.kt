package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.ui.components.ui.switchOffInk
import me.rerere.rikkahub.ui.components.ui.tabPillColor
import me.rerere.rikkahub.ui.theme.presets.ClayDarkScheme
import me.rerere.rikkahub.ui.theme.presets.ClayLightScheme
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import me.rerere.rikkahub.ui.theme.presets.livingPaperLooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The semantic colours (success, warning), the off switch and the selected tab read clearly in
 * every theme path: Clay light and dark, black mode, and derived surfaces (wallpaper colours,
 * custom themes).
 */
class SemanticSurfacesTest {

    private data class Path(val name: String, val scheme: ColorScheme, val surfaces: AppSurfaces, val dark: Boolean)

    private val black = ClayDarkScheme.toAmoled()
    private val wallpaperLight = lightColorScheme(primary = Color(0xFF00639B))
    private val wallpaperDark = darkColorScheme(primary = Color(0xFF93CCFF))

    private val paths = listOf(
        Path("clay light", ClayLightScheme, resolveAppSurfaces(ClayThemePreset, ClayLightScheme, dark = false, amoled = false), dark = false),
        Path("clay dark", ClayDarkScheme, resolveAppSurfaces(ClayThemePreset, ClayDarkScheme, dark = true, amoled = false), dark = true),
        Path("black", black, resolveAppSurfaces(ClayThemePreset, black, dark = true, amoled = true), dark = true),
        Path("wallpaper light", wallpaperLight, resolveAppSurfaces(null, wallpaperLight, dark = false, amoled = false), dark = false),
        Path("wallpaper dark", wallpaperDark, resolveAppSurfaces(null, wallpaperDark, dark = true, amoled = false), dark = true),
    )

    /** The fills text and controls sit on: the page (every living-paper look for Clay), a card, the raised fill. */
    private fun grounds(path: Path): List<Pair<String, Color>> {
        val papers = if (path.name.startsWith("clay")) livingPaperLooks(path.dark) else listOf(path.scheme.background)
        return papers.mapIndexed { i, paper -> "paper $i" to paper } +
            listOf("card" to path.surfaces.card, "raised" to path.surfaces.raised)
    }

    private fun assertAtLeast(minimum: Double, fg: Color, bg: Color, what: String) {
        val ratio = textContrastRatio(fg, bg)
        assertTrue("$what is $ratio:1, needs $minimum:1", ratio >= minimum)
    }

    @Test
    fun `success and warning read as text on every ground, and their on-colours read on them`() {
        paths.forEach { path ->
            val s = path.surfaces
            grounds(path).forEach { (ground, color) ->
                assertAtLeast(4.5, s.success, color, "${path.name} success on $ground")
                assertAtLeast(4.5, s.warning, color, "${path.name} warning on $ground")
            }
            assertAtLeast(4.5, s.onSuccess, s.success, "${path.name} onSuccess on success")
            assertAtLeast(4.5, s.onWarning, s.warning, "${path.name} onWarning on warning")
        }
    }

    @Test
    fun `clay names its own sage and ochre`() {
        val light = resolveAppSurfaces(ClayThemePreset, ClayLightScheme, dark = false, amoled = false)
        val dark = resolveAppSurfaces(ClayThemePreset, ClayDarkScheme, dark = true, amoled = false)
        assertEquals(Color(0xFF3F6633), light.success)
        assertEquals(Color(0xFF7A5618), light.warning)
        assertEquals(Color(0xFFA9C79A), dark.success)
        assertEquals(Color(0xFFE2C27E), dark.warning)
    }

    @Test
    fun `the off switch's edge reaches 3 to 1 on every ground`() {
        paths.forEach { path ->
            val ink = switchOffInk(path.scheme)
            grounds(path).forEach { (ground, color) ->
                assertAtLeast(3.0, ink, color, "${path.name} off switch on $ground")
            }
            // And against its own track, so the thumb's ring shows where the thumb is.
            assertAtLeast(3.0, ink, path.scheme.surfaceContainerHighest, "${path.name} off switch on its track")
        }
    }

    @Test
    fun `the selected tab rides above its track in every mode`() {
        paths.forEach { path ->
            val pill = tabPillColor(path.surfaces, path.scheme, path.dark)
            val track = path.surfaces.raised
            if (path.dark) {
                assertTrue("${path.name}: the pill must be lighter than the track", luminance(pill) > luminance(track))
            } else {
                assertEquals("${path.name}: light keeps the card", path.surfaces.card, pill)
            }
        }
    }

    private fun luminance(color: Color): Double {
        fun channel(c: Float): Double = if (c <= 0.04045f) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
    }
}
