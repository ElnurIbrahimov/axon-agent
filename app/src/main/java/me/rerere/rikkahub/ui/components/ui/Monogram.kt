package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces

/** How many warm tints a monogram picks from: the eight (fill, ink) pairs of `AppSurfaces.iconTints`. */
const val MONOGRAM_TINTS = 8

/**
 * The tint a name always gets, 0 until [MONOGRAM_TINTS]: FNV-1a over the trimmed, lower-cased
 * name, so "Ilqar", " ilqar" and "ILQAR" share one colour on every screen and after a restart.
 * (String.hashCode is stable too, but neighbouring names would land on neighbouring tints.)
 */
fun monogramTint(name: String): Int {
    var hash = 0x811C9DC5.toInt()
    name.trim().lowercase().encodeToByteArray().forEach { byte ->
        hash = hash xor (byte.toInt() and 0xFF)
        hash *= 0x01000193
    }
    return Math.floorMod(hash, MONOGRAM_TINTS)
}

/** The name's first letter or digit, upper-cased ("@ilqar" gives "I"); "?" when it has none. */
fun monogramInitial(name: String): String {
    var index = 0
    while (index < name.length) {
        val codePoint = name.codePointAt(index)
        if (Character.isLetterOrDigit(codePoint)) return String(Character.toChars(codePoint)).uppercase()
        index += Character.charCount(codePoint)
    }
    return "?"
}

/** The (fill, ink) pair [name] wears in the current theme. */
@Composable
@ReadOnlyComposable
fun monogramColors(name: String): Pair<Color, Color> = MaterialTheme.appSurfaces.iconTint(monogramTint(name))

/**
 * A person's face when there is no photo: their initial in the serif on one of the eight warm
 * tints, the same tint for the same name everywhere. Decorative: the name beside it is what a
 * screen reader reads.
 */
@Composable
fun Monogram(name: String, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val (fill, ink) = monogramColors(name)
    val fontSize = with(LocalDensity.current) { (size * 0.46f).toSp() }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(fill)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = monogramInitial(name),
            color = ink,
            maxLines = 1,
            // One glyph: nothing to ellipsize, and it must never wrap.
            softWrap = false,
            overflow = TextOverflow.Clip,
            style = MaterialTheme.typography.titleLarge.copy(
                fontSize = fontSize,
                lineHeight = fontSize,
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.Both,
                ),
            ),
        )
    }
}
