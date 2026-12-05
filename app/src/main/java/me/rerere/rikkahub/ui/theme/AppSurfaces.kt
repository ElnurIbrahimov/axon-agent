package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import me.rerere.rikkahub.ui.theme.presets.ClaySurfacesLight

/**
 * The surfaces Material's ColorScheme has no slot for (and it is final): cards and their
 * shadow, the raised fill, the user bubble, the soft accent, hairlines, the tinted settings
 * icons and the code block.
 */
@Immutable
data class AppSurfaces(
    val card: Color,
    val cardShadow: Color,
    val cardBorder: Color,
    val raised: Color,
    val userBubble: Color,
    val accentContainer: Color,
    val onAccentContainer: Color,
    val hairline: Color,
    /** Eight soft (container, icon) pairs for settings icons; a row picks one by index. */
    val iconTints: List<Pair<Color, Color>>,
    val codeBlock: Color,
    /** Syntax colours drawn from the warm Clay palettes instead of Atom One. */
    val warmCode: Boolean = false,
    /**
     * "It worked": text and icons for a passed check, a connected tool, a granted permission.
     * Reads at 4.5:1 on paper, card and raised; [onSuccess] is text on a [success] fill.
     */
    val success: Color = SuccessLight,
    val onSuccess: Color = OnSuccessLight,
    /** "Look at this": an ochre for things that need attention but are not errors. */
    val warning: Color = WarningLight,
    val onWarning: Color = OnWarningLight,
) {
    fun iconTint(index: Int): Pair<Color, Color> = iconTints[Math.floorMod(index, iconTints.size)]
}

// Sage and ochre from the warm palette, not Material's cool green: they sit on paper. The same
// pairs serve the derived surfaces (wallpaper colours, custom themes, black mode), whose
// containers stay close enough in lightness for both to keep 4.5:1 (AppSurfacesTest).
internal val SuccessLight = Color(0xFF3F6633)
internal val OnSuccessLight = Color(0xFFFFFFFF)
internal val WarningLight = Color(0xFF7A5618)
internal val OnWarningLight = Color(0xFFFFFFFF)
internal val SuccessDark = Color(0xFFA9C79A)
internal val OnSuccessDark = Color(0xFF1A2615)
internal val WarningDark = Color(0xFFE2C27E)
internal val OnWarningDark = Color(0xFF3A2A08)

val LocalAppSurfaces = staticCompositionLocalOf { ClaySurfacesLight }

val MaterialTheme.appSurfaces: AppSurfaces
    @Composable
    @ReadOnlyComposable
    get() = LocalAppSurfaces.current

/** Surfaces for a scheme with no hand-made set: custom themes, wallpaper colours, black mode. */
fun deriveAppSurfaces(scheme: ColorScheme, dark: Boolean): AppSurfaces {
    val tints = listOf(
        scheme.primaryContainer to scheme.onPrimaryContainer,
        scheme.secondaryContainer to scheme.onSecondaryContainer,
        scheme.tertiaryContainer to scheme.onTertiaryContainer,
        scheme.surfaceContainerHighest to scheme.onSurfaceVariant,
    )
    return AppSurfaces(
        card = if (dark) scheme.surfaceContainer else scheme.surfaceContainerLowest,
        cardShadow = if (dark) Color.Transparent else Color.Black.copy(alpha = 0.08f),
        cardBorder = scheme.outlineVariant.copy(alpha = if (dark) 0.6f else 0.4f),
        raised = scheme.surfaceContainerHigh,
        userBubble = scheme.surfaceContainerHighest,
        accentContainer = scheme.primaryContainer,
        onAccentContainer = scheme.onPrimaryContainer,
        hairline = scheme.outlineVariant.copy(alpha = 0.5f),
        iconTints = tints + tints,
        codeBlock = scheme.surfaceContainer,
        success = if (dark) SuccessDark else SuccessLight,
        onSuccess = if (dark) OnSuccessDark else OnSuccessLight,
        warning = if (dark) WarningDark else WarningLight,
        onWarning = if (dark) OnWarningDark else OnWarningLight,
    )
}

/**
 * The surfaces AxonTheme provides. A preset's own set wins, except in black mode, where
 * the converted (black) scheme is the truth. Wallpaper colours have no preset and derive.
 */
fun resolveAppSurfaces(preset: PresetTheme?, scheme: ColorScheme, dark: Boolean, amoled: Boolean): AppSurfaces {
    val own = preset?.surfaces
    return if (own != null && !(dark && amoled)) own(dark) else deriveAppSurfaces(scheme, dark)
}
