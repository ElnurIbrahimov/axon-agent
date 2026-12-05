package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.theme.presets.CLAY_THEME_ID
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Paper & Clay is the theme a fresh install sees, and its text reads in both modes. */
class ClayThemeTest {

    private val light = ClayThemePreset.getColorScheme(dark = false)
    private val dark = ClayThemePreset.getColorScheme(dark = true)

    private fun assertAtLeast(minimum: Double, fg: Color, bg: Color, pair: String) {
        val ratio = textContrastRatio(fg, bg)
        assertTrue("$pair is $ratio:1, needs $minimum:1", ratio >= minimum)
    }

    @Test
    fun `clay is the first preset, the default and the fallback`() {
        assertEquals(CLAY_THEME_ID, PresetThemes.first().id)
        assertEquals(CLAY_THEME_ID, Settings().themeId)
        assertEquals(CLAY_THEME_ID, findPresetTheme("no-such-theme").id)
    }

    @Test
    fun `wallpaper colours are off by default`() {
        assertFalse(Settings().dynamicColor)
    }

    @Test
    fun `paper tokens are the spec values`() {
        assertEquals(Color(0xFFF4F1EA), light.background)
        assertEquals(Color(0xFF2B2A27), light.onSurface)
        assertEquals(Color(0xFF68645B), light.onSurfaceVariant)
        assertEquals(Color(0xFF68645B), light.secondary)
        assertEquals(Color(0xFFEFE3D9), light.primaryContainer)
        assertEquals(Color(0xFFA04E31), light.onPrimaryContainer)
        assertEquals(Color(0xFF151515), dark.background)
        assertEquals(Color(0xFFF9F9F7), dark.onSurface)
        assertEquals(Color(0xFFADA89D), dark.onSurfaceVariant)
        assertEquals(Color(0xFFADA89D), dark.secondary)
        assertEquals(Color(0xFFD97757), dark.primary)
        assertEquals(Color(0xFF1F1A17), dark.onPrimary)
    }

    @Test
    fun `body text pairs reach 4_5 to 1 in both modes`() {
        listOf("light" to light, "dark" to dark).forEach { (mode, s) ->
            assertAtLeast(4.5, s.onSurface, s.background, "$mode on-surface/paper")
            assertAtLeast(4.5, s.onSurfaceVariant, s.background, "$mode secondary/paper")
            assertAtLeast(4.5, s.onSurfaceVariant, s.surfaceContainerHigh, "$mode secondary/raised")
            assertAtLeast(4.5, s.secondary, s.surfaceContainerHigh, "$mode secondary slot/raised")
            assertAtLeast(4.5, s.onPrimary, s.primary, "$mode on-primary/primary")
            assertAtLeast(4.5, s.onPrimaryContainer, s.primaryContainer, "$mode onAccent/accent")
            assertAtLeast(4.5, s.onSurface, s.surfaceContainerLowest, "$mode on-surface/card")
        }
    }

    @Test
    fun `secondary text reaches 4_5 to 1 on the user bubble`() {
        // The spec's user-bubble colours, written out so the check does not depend on which
        // scheme slot happens to carry them.
        listOf(light to Color(0xFFE8E2D5), dark to Color(0xFF2F2F2D)).forEach { (s, bubble) ->
            assertAtLeast(4.5, s.onSurfaceVariant, bubble, "secondary/user bubble $bubble")
            assertAtLeast(4.5, s.secondary, bubble, "secondary slot/user bubble $bubble")
        }
    }

    @Test
    fun `large titles and the accent on paper reach 3 to 1`() {
        listOf(light, dark).forEach { s ->
            assertAtLeast(3.0, s.onSurface, s.background, "title/paper")
            assertAtLeast(3.0, s.primary, s.background, "terracotta/paper")
        }
    }
}
