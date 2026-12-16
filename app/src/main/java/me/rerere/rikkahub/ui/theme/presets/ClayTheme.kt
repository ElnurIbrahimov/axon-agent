package me.rerere.rikkahub.ui.theme.presets

import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSurfaces
import me.rerere.rikkahub.ui.theme.PresetTheme

const val CLAY_THEME_ID = me.rerere.rikkahub.data.datastore.DEFAULT_THEME_ID

/**
 * Paper & Clay, the default theme: warm paper surfaces, a terracotta accent and no neutral
 * greys, polished equally in light and dark.
 */
val ClayThemePreset by lazy {
    PresetTheme(
        id = CLAY_THEME_ID,
        name = { Text(stringResource(id = R.string.theme_name_clay)) },
        standardLight = ClayLightScheme,
        standardDark = ClayDarkScheme,
        surfaces = { dark -> if (dark) ClaySurfacesDark else ClaySurfacesLight },
    )
}

// The light primary is one step darker than the spec's first draft so button labels keep
// 4.5:1, and secondary text (onSurfaceVariant and secondary) sits further from paper in both
// modes so it keeps 4.5:1 on paper, card, raised and the user bubble (see the plan's spec
// deviations).
internal val ClayLightScheme = lightColorScheme(
    primary = Color(0xFFBB5836),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEFE3D9),
    onPrimaryContainer = Color(0xFFA04E31),
    secondary = Color(0xFF68645B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8E2D5),
    onSecondaryContainer = Color(0xFF2B2A27),
    tertiary = Color(0xFF8A6420),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF1E6CC),
    onTertiaryContainer = Color(0xFF5A4115),
    error = Color(0xFFB03D2E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF8E1DC),
    onErrorContainer = Color(0xFF7E2418),
    background = Color(0xFFF4F1EA),
    onBackground = Color(0xFF2B2A27),
    surface = Color(0xFFF4F1EA),
    onSurface = Color(0xFF2B2A27),
    surfaceVariant = Color(0xFFEDE8DD),
    onSurfaceVariant = Color(0xFF68645B),
    surfaceTint = Color(0xFFBB5836),
    inverseSurface = Color(0xFF33312C),
    inverseOnSurface = Color(0xFFF4F1EA),
    inversePrimary = Color(0xFFF0A487),
    outline = Color(0xFFADA597),
    outlineVariant = Color(0xFFE2DCD0),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFFFCFBF7),
    surfaceDim = Color(0xFFE6E1D6),
    surfaceContainerLowest = Color(0xFFFCFBF7),
    surfaceContainerLow = Color(0xFFF8F6F0),
    surfaceContainer = Color(0xFFF0ECE3),
    surfaceContainerHigh = Color(0xFFEDE8DD),
    surfaceContainerHighest = Color(0xFFE8E2D5),
)

internal val ClayDarkScheme = darkColorScheme(
    primary = Color(0xFFD97757),
    onPrimary = Color(0xFF1F1A17),
    primaryContainer = Color(0xFF4A3A32),
    onPrimaryContainer = Color(0xFFE9A68C),
    secondary = Color(0xFFADA89D),
    onSecondary = Color(0xFF151515),
    secondaryContainer = Color(0xFF313131),
    onSecondaryContainer = Color(0xFFECE8DF),
    tertiary = Color(0xFFE2C27E),
    onTertiary = Color(0xFF3A2A08),
    tertiaryContainer = Color(0xFF463D2A),
    onTertiaryContainer = Color(0xFFF1DFB4),
    error = Color(0xFFF2B8AE),
    onError = Color(0xFF5F1508),
    errorContainer = Color(0xFF7E2A1E),
    onErrorContainer = Color(0xFFFFDAD3),
    background = Color(0xFF151515),
    onBackground = Color(0xFFF9F9F7),
    surface = Color(0xFF151515),
    onSurface = Color(0xFFF9F9F7),
    surfaceVariant = Color(0xFF313131),
    onSurfaceVariant = Color(0xFFADA89D),
    surfaceTint = Color(0xFFD97757),
    inverseSurface = Color(0xFFECE8DF),
    inverseOnSurface = Color(0xFF20201F),
    inversePrimary = Color(0xFFBB5836),
    outline = Color(0xFF7A766C),
    outlineVariant = Color(0xFF313131),
    scrim = Color(0xFF000000),
    surfaceBright = Color(0xFF313131),
    surfaceDim = Color(0xFF101010),
    surfaceContainerLowest = Color(0xFF101010),
    surfaceContainerLow = Color(0xFF1B1B1A),
    surfaceContainer = Color(0xFF20201F),
    surfaceContainerHigh = Color(0xFF313131),
    surfaceContainerHighest = Color(0xFF3A3A39),
)

// The spec writes hairlines as CSS #RRGGBBAA; Compose's Color takes 0xAARRGGBB, so
// #0000000D is Color(0x0D000000) and #FFFFFF0D is Color(0x0DFFFFFF).
val ClaySurfacesLight = AppSurfaces(
    card = Color(0xFFFCFBF7),
    cardShadow = Color(0x1A5A3A22),
    cardBorder = Color(0x14000000),
    raised = Color(0xFFEDE8DD),
    userBubble = Color(0xFFE8E2D5),
    accentContainer = Color(0xFFEFE3D9),
    onAccentContainer = Color(0xFFA04E31),
    hairline = Color(0x0D000000),
    iconTints = listOf(
        Color(0xFFF3E1D8) to Color(0xFFA04E31), // terracotta
        Color(0xFFF1E6CC) to Color(0xFF7A5618), // ochre
        Color(0xFFE1EADB) to Color(0xFF4E6B3F), // sage
        Color(0xFFDFE5EE) to Color(0xFF3F5A7A), // slate
        Color(0xFFEADDE8) to Color(0xFF6E4566), // plum
        Color(0xFFD9EAE6) to Color(0xFF2F6B60), // teal
        Color(0xFFF2DDDF) to Color(0xFF94404B), // rose
        Color(0xFFE7E3D6) to Color(0xFF5E5A4C), // stone
    ),
    codeBlock = Color(0xFFEDE8DD),
    warmCode = true,
    success = Color(0xFF3F6633),
    onSuccess = Color(0xFFFFFFFF),
    warning = Color(0xFF7A5618),
    onWarning = Color(0xFFFFFFFF),
)

val ClaySurfacesDark = AppSurfaces(
    // A step above the page with a 12% edge, so cards (and the message box) read as a layer.
    card = Color(0xFF20201F),
    cardShadow = Color(0x00000000),
    cardBorder = Color(0x1FFFFFFF),
    raised = Color(0xFF313131),
    userBubble = Color(0xFF2F2F2D),
    accentContainer = Color(0xFF4A3A32),
    onAccentContainer = Color(0xFFE9A68C),
    hairline = Color(0x0DFFFFFF),
    iconTints = listOf(
        Color(0xFF4A3A32) to Color(0xFFE9A68C),
        Color(0xFF463D2A) to Color(0xFFE2C27E),
        Color(0xFF34402F) to Color(0xFFA9C79A),
        Color(0xFF2F3A47) to Color(0xFFA8BFDC),
        Color(0xFF403040) to Color(0xFFD5AACB),
        Color(0xFF2C403C) to Color(0xFF93CFC2),
        Color(0xFF45302F) to Color(0xFFE7A3AA),
        Color(0xFF3B3934) to Color(0xFFCFC9B8),
    ),
    codeBlock = Color(0xFF1E1E1D),
    warmCode = true,
    success = Color(0xFFA9C79A),
    onSuccess = Color(0xFF1A2615),
    warning = Color(0xFFE2C27E),
    onWarning = Color(0xFF3A2A08),
)

/** One moment of the living paper: the minute of the day it is reached, and its colour. */
internal data class PaperKeyframe(val minute: Int, val paper: Color)

// The paper through a day, in four looks: a cooler, brighter sheet in the morning, Clay's own
// paper through the middle of the day, a warmer one after sunset and the deepest at night (held
// from late evening until dawn). Each look keeps every text pair at 4.5:1 (LivingPaperTest).
private val MorningLight = Color(0xFFF6F4EE)
private val NoonLight = Color(0xFFF4F1EA)
private val EveningLight = Color(0xFFF2ECE1)
private val NightLight = Color(0xFFEFE8DB)
private val MorningDark = Color(0xFF131416)
private val NoonDark = Color(0xFF151515)
private val EveningDark = Color(0xFF171614)
private val NightDark = Color(0xFF1A1714)

private fun paperDay(morning: Color, noon: Color, evening: Color, night: Color) = listOf(
    PaperKeyframe(5 * 60, night),
    PaperKeyframe(7 * 60 + 30, morning),
    PaperKeyframe(12 * 60, noon),
    PaperKeyframe(16 * 60, noon),
    PaperKeyframe(19 * 60 + 30, evening),
    PaperKeyframe(22 * 60 + 30, night),
)

internal val LivingPaperLight = paperDay(MorningLight, NoonLight, EveningLight, NightLight)
internal val LivingPaperDark = paperDay(MorningDark, NoonDark, EveningDark, NightDark)

/** The four looks of the living paper in one mode, for the contrast test and the theme tiles. */
internal fun livingPaperLooks(dark: Boolean): List<Color> =
    if (dark) listOf(MorningDark, NoonDark, EveningDark, NightDark) else listOf(MorningLight, NoonLight, EveningLight, NightLight)

/**
 * The Clay paper at [minuteOfDay] (0 until 1440): the keyframes around it, mixed by how far the
 * day has got between them, so the sheet creeps rather than steps.
 */
internal fun livingPaper(minuteOfDay: Int, dark: Boolean): Color {
    val frames = if (dark) LivingPaperDark else LivingPaperLight
    val day = 24 * 60
    val minute = Math.floorMod(minuteOfDay, day)
    // The frame at or before this minute, wrapping to the last one before the first frame.
    val beforeIndex = frames.indexOfLast { it.minute <= minute }.let { if (it < 0) frames.lastIndex else it }
    val before = frames[beforeIndex]
    val after = frames[(beforeIndex + 1) % frames.size]
    // A held look (noon through the afternoon, night until dawn) is the keyframe exactly.
    if (before.paper == after.paper) return before.paper
    val span = Math.floorMod(after.minute - before.minute, day).takeIf { it > 0 } ?: day
    val into = Math.floorMod(minute - before.minute, day)
    return androidx.compose.ui.graphics.lerp(before.paper, after.paper, into.toFloat() / span)
}
