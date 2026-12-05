package me.rerere.rikkahub.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import me.rerere.highlight.HighlightTextColorPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolved code-block colors: the syntax palette plus the surfaces and chrome colors it is
 * actually rendered on. Atom One palettes are designed for their own backgrounds; against a
 * themed `surfaceContainer` (Claude cream, AMOLED, custom seeds) some tokens fall below the
 * readable small-text threshold. Failing tokens are minimally moved toward black/white,
 * preserving recognisable syntax categories rather than recoloring them from the accent.
 */
internal data class CodeBlockColors(
    val background: Color,
    val headerBackground: Color,
    val headerText: Color,
    val lineNumber: Color,
    val palette: HighlightTextColorPalette,
)

internal fun textContrastRatio(foreground: Color, background: Color): Double {
    val bg = background.opaque()
    val fg = foreground.compositeOver(bg)
    val l1 = relativeLuminance(fg)
    val l2 = relativeLuminance(bg)
    val lighter = maxOf(l1, l2)
    val darker = minOf(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

internal fun ensureCodeContrast(seed: Color, background: Color, minimum: Double = 4.5): Color {
    val bg = background.opaque()
    val opaque = seed.compositeOver(bg)
    if (textContrastRatio(opaque, bg) >= minimum) return opaque

    val black = Color.Black
    val white = Color.White
    val endpoint = if (textContrastRatio(black, bg) >= textContrastRatio(white, bg)) black else white

    // Smallest interpolation toward the endpoint that passes. 24 iterations bound the work;
    // each candidate is quantized to the same 8-bit sRGB the renderer produces before the
    // final check, so rounding cannot return a supposedly-passing but actually-failing color.
    var low = 0f
    var high = 1f
    var best: Color? = null
    repeat(24) {
        val mid = (low + high) / 2f
        val candidate = lerpRgb(opaque, endpoint, mid).quantized()
        if (textContrastRatio(candidate, bg) >= minimum) {
            best = candidate
            high = mid
        } else {
            low = mid
        }
    }
    return best ?: endpoint.quantized()
}

internal fun resolveCodeBlockColors(
    scheme: ColorScheme,
    dark: Boolean,
    background: Color = scheme.surfaceContainer,
    headerBackground: Color = scheme.surfaceContainerHighest,
    warm: Boolean = false,
): CodeBlockColors {
    val base = when {
        warm && dark -> ClayCodeDarkPalette
        warm -> ClayCodeLightPalette
        dark -> AtomOneDarkPalette
        else -> AtomOneLightPalette
    }
    return CodeBlockColors(
        background = background,
        headerBackground = headerBackground,
        headerText = ensureCodeContrast(scheme.onSurfaceVariant, headerBackground),
        lineNumber = ensureCodeContrast(scheme.onSurfaceVariant, background),
        palette = base.mapColors { ensureCodeContrast(it, background) },
    )
}

private inline fun HighlightTextColorPalette.mapColors(transform: (Color) -> Color) = HighlightTextColorPalette(
    keyword = transform(keyword),
    string = transform(string),
    number = transform(number),
    comment = transform(comment),
    function = transform(function),
    operator = transform(operator),
    punctuation = transform(punctuation),
    className = transform(className),
    property = transform(property),
    boolean = transform(boolean),
    variable = transform(variable),
    tag = transform(tag),
    attrName = transform(attrName),
    attrValue = transform(attrValue),
    fallback = transform(fallback),
)

private fun Color.opaque(): Color = copy(alpha = 1f, red = red, green = green, blue = blue)

internal fun Color.compositeOver(background: Color): Color {
    val a = alpha
    if (a >= 1f) return this
    if (a <= 0f) return background
    return Color(
        red = red * a + background.red * (1f - a),
        green = green * a + background.green * (1f - a),
        blue = blue * a + background.blue * (1f - a),
    )
}

private fun Color.quantized(): Color = Color(
    red = (red * 255f).roundToInt().coerceIn(0, 255) / 255f,
    green = (green * 255f).roundToInt().coerceIn(0, 255) / 255f,
    blue = (blue * 255f).roundToInt().coerceIn(0, 255) / 255f,
)

private fun lerpRgb(from: Color, to: Color, t: Float): Color = Color(
    red = from.red + (to.red - from.red) * t,
    green = from.green + (to.green - from.green) * t,
    blue = from.blue + (to.blue - from.blue) * t,
)

private fun relativeLuminance(color: Color): Double {
    fun channel(value: Float): Double {
        val c = value.toDouble()
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * channel(color.red) + 0.7152 * channel(color.green) + 0.0722 * channel(color.blue)
}

private fun Double.pow(exponent: Double): Double = if (this <= 0.0) 0.0 else Math.pow(this, exponent)
