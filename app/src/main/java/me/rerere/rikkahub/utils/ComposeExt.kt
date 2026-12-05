package me.rerere.rikkahub.utils

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.insert
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp

/**
 * The two paddings added side by side. Each side is summed when it is read, so a page that hands
 * `padding + PaddingValues(...)` to Modifier.padding or a list's contentPadding reads AppPage's
 * padding at layout time and is not recomposed while the title collapses or the keyboard moves.
 */
operator fun PaddingValues.plus(other: PaddingValues): PaddingValues = PaddingSum(this, other)

/** These paddings less [other] on each side, never below zero; read when asked, like [plus]. */
operator fun PaddingValues.minus(other: PaddingValues): PaddingValues = PaddingDifference(this, other)

/** Only the chosen sides of these paddings, the rest zero; read when asked, like [plus]. */
fun PaddingValues.only(
    start: Boolean = false,
    top: Boolean = false,
    end: Boolean = false,
    bottom: Boolean = false,
): PaddingValues = PaddingSides(this, start, top, end, bottom)

private data class PaddingSum(val first: PaddingValues, val second: PaddingValues) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
        first.calculateLeftPadding(layoutDirection) + second.calculateLeftPadding(layoutDirection)

    override fun calculateTopPadding() = first.calculateTopPadding() + second.calculateTopPadding()

    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
        first.calculateRightPadding(layoutDirection) + second.calculateRightPadding(layoutDirection)

    override fun calculateBottomPadding() = first.calculateBottomPadding() + second.calculateBottomPadding()
}

private data class PaddingDifference(val first: PaddingValues, val second: PaddingValues) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
        (first.calculateLeftPadding(layoutDirection) - second.calculateLeftPadding(layoutDirection)).coerceAtLeast(0.dp)

    override fun calculateTopPadding() =
        (first.calculateTopPadding() - second.calculateTopPadding()).coerceAtLeast(0.dp)

    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
        (first.calculateRightPadding(layoutDirection) - second.calculateRightPadding(layoutDirection)).coerceAtLeast(0.dp)

    override fun calculateBottomPadding() =
        (first.calculateBottomPadding() - second.calculateBottomPadding()).coerceAtLeast(0.dp)
}

private data class PaddingSides(
    val inner: PaddingValues,
    val start: Boolean,
    val top: Boolean,
    val end: Boolean,
    val bottom: Boolean,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
        if (if (layoutDirection == LayoutDirection.Ltr) start else end) inner.calculateLeftPadding(layoutDirection) else 0.dp

    override fun calculateTopPadding() = if (top) inner.calculateTopPadding() else 0.dp

    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
        if (if (layoutDirection == LayoutDirection.Ltr) end else start) inner.calculateRightPadding(layoutDirection) else 0.dp

    override fun calculateBottomPadding() = if (bottom) inner.calculateBottomPadding() else 0.dp
}

fun Color.toCssHex(): String {
    val alpha = (alpha * 255).toInt()
    val red = (red * 255).toInt()
    val green = (green * 255).toInt()
    val blue = (blue * 255).toInt()
    return "#${String.format("%02X%02X%02X%02X", red, green, blue, alpha)}"
}

@Composable
fun Dp.toSp(): TextUnit = with(LocalDensity.current) {
    this@toSp.toSp()
}

@Composable
fun TextUnit.toDp(): Dp = with(LocalDensity.current) {
    // Density.toDp(TextUnit) 仅支持 Sp 单位，Em/Unspecified 会抛 "Only Sp can convert to Px"
    if (this@toDp.isSp) this@toDp.toDp() else 0.dp
}

fun TextFieldState.insertAtCursor(text: String) {
    this.edit {
        insert(selection.start, text)
    }
}
