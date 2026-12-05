package me.rerere.rikkahub.ui.theme

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.ListItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.presets.ClayDarkScheme
import me.rerere.rikkahub.ui.theme.presets.ClayLightScheme
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesDark
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight
import me.rerere.rikkahub.ui.theme.presets.ClayThemePreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every theme path yields a full set of surfaces, and the shape scale is the spec's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppSurfacesTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `clay carries its own surfaces in both modes`() {
        val light = resolveAppSurfaces(ClayThemePreset, ClayThemePreset.getColorScheme(false), dark = false, amoled = false)
        assertEquals(Color(0xFFFCFBF7), light.card)
        assertEquals(Color(0xFFEDE8DD), light.raised)
        assertEquals(Color(0xFFE8E2D5), light.userBubble)
        assertEquals(Color(0x0D000000), light.hairline)
        assertEquals(Color(0xFFEDE8DD), light.codeBlock)

        val dark = resolveAppSurfaces(ClayThemePreset, ClayThemePreset.getColorScheme(true), dark = true, amoled = false)
        assertEquals(Color(0xFF20201F), dark.card)
        assertEquals(Color(0xFF313131), dark.raised)
        assertEquals(Color(0xFF2F2F2D), dark.userBubble)
        assertEquals(Color(0x0DFFFFFF), dark.hairline)
        assertEquals(Color(0xFF1E1E1D), dark.codeBlock)
    }

    @Test
    fun `black mode derives its surfaces from the black scheme`() {
        val scheme = ClayThemePreset.getColorScheme(true).toAmoled()
        val surfaces = resolveAppSurfaces(ClayThemePreset, scheme, dark = true, amoled = true)

        assertEquals(scheme.surfaceContainer, surfaces.card)
        assertTrue(surfaces.card.luminance() < 0.02f)
        assertEquals(Color.Transparent, surfaces.cardShadow)
    }

    @Test
    fun `wallpaper colours and custom themes still get every surface`() {
        val wallpaper = lightColorScheme(primary = Color(0xFF00639B))
        val derived = resolveAppSurfaces(preset = null, scheme = wallpaper, dark = false, amoled = false)
        assertEquals(wallpaper.surfaceContainerLowest, derived.card)
        assertEquals(wallpaper.primaryContainer, derived.accentContainer)
        assertEquals(8, derived.iconTints.size)

        val custom = CustomTheme(primaryColorArgb = 0xFF00639B)
        val preset = findThemeById(custom.id, listOf(custom))!!
        val fromCustom = resolveAppSurfaces(preset, preset.getColorScheme(true), dark = true, amoled = false)
        assertEquals(preset.getColorScheme(true).surfaceContainer, fromCustom.card)
    }

    @Test
    fun `clay icon tints and the accent read clearly`() {
        listOf(ClaySurfacesLight, ClaySurfacesDark).forEach { s ->
            assertEquals(8, s.iconTints.size)
            s.iconTints.forEach { (container, icon) ->
                assertTrue("$icon on $container", textContrastRatio(icon, container) >= 3.0)
            }
            assertTrue(textContrastRatio(s.onAccentContainer, s.accentContainer) >= 4.5)
            assertEquals(s.iconTints[1], s.iconTint(9))
        }
    }

    @Test
    fun `the soft accent text reads on card and paper in both modes`() {
        listOf(
            Triple("light", ClayLightScheme, ClaySurfacesLight),
            Triple("dark", ClayDarkScheme, ClaySurfacesDark),
        ).forEach { (mode, scheme, s) ->
            val onCard = textContrastRatio(s.onAccentContainer, s.card)
            val onPaper = textContrastRatio(s.onAccentContainer, scheme.background)
            assertTrue("$mode accent on card is $onCard", onCard >= 4.5)
            assertTrue("$mode accent on paper is $onPaper", onPaper >= 4.5)
        }
    }

    @Test
    fun `the shape scale is the spec's`() {
        assertEquals(RoundedCornerShape(8.dp), AppShapes.extraSmall)
        assertEquals(RoundedCornerShape(12.dp), AppShapes.small)
        assertEquals(RoundedCornerShape(16.dp), AppShapes.medium)
        assertEquals(RoundedCornerShape(20.dp), AppShapes.large)
        assertEquals(RoundedCornerShape(28.dp), AppShapes.extraLarge)
        assertEquals(
            RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomEnd = 6.dp, bottomStart = 20.dp),
            UserBubbleShape,
        )
    }

    @Test
    fun `card and row text stays onSurface on the paper fills`() {
        val black = ClayDarkScheme.toAmoled()
        val cases = listOf(
            Triple("light", ClayLightScheme, ClaySurfacesLight),
            Triple("dark", ClayDarkScheme, ClaySurfacesDark),
            Triple("black", black, resolveAppSurfaces(ClayThemePreset, black, dark = true, amoled = true)),
        )
        val seen = mutableMapOf<String, Color>()
        compose.setContent {
            Column {
                cases.forEach { (mode, scheme, surfaces) ->
                    MaterialTheme(colorScheme = scheme) {
                        CompositionLocalProvider(LocalAppSurfaces provides surfaces) {
                            Card(colors = CustomColors.cardColors) { seen["$mode card"] = LocalContentColor.current }
                            Card(colors = CustomColors.cardColorsOnSurfaceContainer) {
                                seen["$mode raised card"] = LocalContentColor.current
                            }
                            ListItem(
                                headlineContent = { seen["$mode row"] = LocalContentColor.current },
                                colors = CustomColors.listItemColors,
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        cases.forEach { (mode, scheme, _) ->
            listOf("card", "raised card", "row").forEach { part ->
                assertEquals("$mode $part", scheme.onSurface, seen["$mode $part"])
            }
        }
    }

    @Test
    fun `a soft shadow composes in light and in dark`() {
        var dark by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalDarkMode provides dark) {
                MaterialTheme(shapes = AppShapes) {
                    Box(Modifier.size(80.dp).softShadow()) { Text("floating") }
                }
            }
        }
        compose.onNodeWithText("floating").assertExists()
        dark = true
        compose.waitForIdle()
        compose.onNodeWithText("floating").assertExists()
    }
}
