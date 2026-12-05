package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Fades the ends of a horizontally scrolling row (chips, filters) where more content lies past
 * the edge, instead of cutting a chip off mid-word ("Sk…"). Pass the row's scroll state (a
 * `rememberScrollState()` or a `LazyListState`); an end that has nothing more stays sharp. Read
 * in the draw phase, so scrolling never recomposes.
 */
fun Modifier.fadingEdges(state: ScrollableState, width: Dp = 24.dp): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        val edge = width.toPx().coerceAtMost(size.width / 3f)
        if (edge <= 0f) return@drawWithContent
        val rtl = layoutDirection == LayoutDirection.Rtl
        // In a right-to-left row "backward" content lies to the right.
        val fadeLeft = if (rtl) state.canScrollForward else state.canScrollBackward
        val fadeRight = if (rtl) state.canScrollBackward else state.canScrollForward
        if (fadeLeft) {
            drawRect(
                brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = edge),
                topLeft = Offset.Zero,
                size = size.copy(width = edge),
                blendMode = BlendMode.DstIn,
            )
        }
        if (fadeRight) {
            drawRect(
                brush = Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - edge, endX = size.width),
                topLeft = Offset(size.width - edge, 0f),
                size = size.copy(width = edge),
                blendMode = BlendMode.DstIn,
            )
        }
    }
