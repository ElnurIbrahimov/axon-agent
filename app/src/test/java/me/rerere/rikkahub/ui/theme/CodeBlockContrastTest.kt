package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.ui.theme.presets.AutumnThemePreset
import me.rerere.rikkahub.ui.theme.presets.BlackThemePreset
import me.rerere.rikkahub.ui.theme.presets.ClaudeThemePreset
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import me.rerere.rikkahub.ui.theme.presets.MinimalThemePreset
import me.rerere.rikkahub.ui.theme.presets.OceanThemePreset
import me.rerere.rikkahub.ui.theme.presets.SakuraThemePreset
import me.rerere.rikkahub.ui.theme.presets.SpringThemePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeBlockContrastTest {

    private val presets = listOf(
        ClayThemePreset,
        SakuraThemePreset,
        OceanThemePreset,
        SpringThemePreset,
        AutumnThemePreset,
        BlackThemePreset,
        MinimalThemePreset,
        ClaudeThemePreset,
    )

    private fun assertResolvedReadable(resolved: CodeBlockColors) {
        val tokens = with(resolved.palette) {
            listOf(
                keyword, string, number, comment, function, operator, punctuation,
                className, property, boolean, variable, tag, attrName, attrValue, fallback,
            )
        }
        tokens.forEach { token ->
            assertTrue("token $token on ${resolved.background}", textContrastRatio(token, resolved.background) >= 4.5)
        }
        assertTrue(textContrastRatio(resolved.headerText, resolved.headerBackground) >= 4.5)
        assertTrue(textContrastRatio(resolved.lineNumber, resolved.background) >= 4.5)
    }

    private fun assertPaletteReadable(scheme: androidx.compose.material3.ColorScheme, dark: Boolean) {
        val resolved = resolveCodeBlockColors(scheme, dark)
        val tokens = with(resolved.palette) {
            listOf(
                keyword, string, number, comment, function, operator, punctuation,
                className, property, boolean, variable, tag, attrName, attrValue, fallback,
            )
        }
        tokens.forEach { token ->
            assertTrue(
                "token $token on ${resolved.background}",
                textContrastRatio(token, resolved.background) >= 4.5,
            )
        }
        assertTrue(
            "header text on ${resolved.headerBackground}",
            textContrastRatio(resolved.headerText, resolved.headerBackground) >= 4.5,
        )
        assertTrue(
            "line numbers on ${resolved.background}",
            textContrastRatio(resolved.lineNumber, resolved.background) >= 4.5,
        )
    }

    @Test
    fun `claude comment was below the threshold before adjustment`() {
        listOf(false, true).forEach { dark ->
            val scheme = ClaudeThemePreset.getColorScheme(dark)
            val raw = if (dark) AtomOneDarkPalette else AtomOneLightPalette
            assertTrue(
                "dark=$dark",
                textContrastRatio(raw.comment, scheme.surfaceContainer) < 4.5,
            )
        }
    }

    @Test
    fun `every preset token is readable in both modes`() {
        presets.forEach { preset ->
            assertPaletteReadable(preset.getColorScheme(dark = false), dark = false)
            assertPaletteReadable(preset.getColorScheme(dark = true), dark = true)
        }
    }

    @Test
    fun `passing colors are preserved`() {
        val background = Color(0xFF000000)
        assertEquals(Color(0xFFFFFFFF), ensureCodeContrast(Color(0xFFFFFFFF), background))
        assertEquals(Color(0xFF000000), ensureCodeContrast(Color(0xFF000000), Color(0xFFFFFFFF)))
    }

    @Test
    fun `translucent seed is composited before the check`() {
        val background = Color(0xFF000000)
        val translucent = Color(1f, 1f, 1f, alpha = 0.2f)
        val adjusted = ensureCodeContrast(translucent, background)
        assertTrue(textContrastRatio(adjusted, background) >= 4.5)
    }

    @Test
    fun `result is always readable after 8-bit quantization`() {
        listOf(
            Color(0xFF9CA0A4) to Color(0xFFF2F0E8),
            Color(0xFF5C6370) to Color(0xFF2B2A27),
            Color(0xFF777777) to Color(0xFF777777),
        ).forEach { (seed, bg) ->
            val adjusted = ensureCodeContrast(seed, bg)
            assertTrue("$seed on $bg", textContrastRatio(adjusted, bg) >= 4.5)
        }
    }

    @Test
    fun `clay code reads on the clay code block in both modes`() {
        listOf(false to ClaySurfacesLight, true to ClaySurfacesDark).forEach { (dark, surfaces) ->
            val resolved = resolveCodeBlockColors(
                ClayThemePreset.getColorScheme(dark), dark,
                background = surfaces.codeBlock, headerBackground = surfaces.codeBlock, warm = surfaces.warmCode,
            )
            assertEquals(surfaces.codeBlock, resolved.background)
            assertResolvedReadable(resolved)
            // The warm palette keeps 4.5:1 on its own block by itself, with no nudging.
            assertEquals("dark=$dark", if (dark) ClayCodeDarkPalette else ClayCodeLightPalette, resolved.palette)
        }
    }

    @Test
    fun `clay uses the warm palette, other themes keep Atom One`() {
        assertTrue(ClaySurfacesLight.warmCode)
        val warm = resolveCodeBlockColors(ClayThemePreset.getColorScheme(false), false, warm = true)
        assertEquals(ensureCodeContrast(ClayCodeLightPalette.keyword, warm.background), warm.palette.keyword)
        val plain = resolveCodeBlockColors(SakuraThemePreset.getColorScheme(false), false)
        assertEquals(ensureCodeContrast(AtomOneLightPalette.keyword, plain.background), plain.palette.keyword)
    }
}
