package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The glide: critically damped (no overshoot), settled in about 120 ms. When content grows by Δ
 * the window is Δ behind its target and closes the gap on this spring instead of jumping.
 */
internal val GlideSpring: SpringSpec<Float> = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 2_000f,
    visibilityThreshold = 0.5f,
)

/**
 * A window onto content that grows at its end. Up to [maxHeight] it is as tall as its content; past
 * that it shows the content's newest end ([anchorEnd]) or its start. When the content grows, the
 * lines already shown glide up on [GlideSpring] instead of jumping a line; the newest line slides in
 * from under the bottom edge.
 *
 * Nothing scrolls inside it, so a drag on it moves the page.
 *
 * @param maxHeight the tallest the window gets; [Dp.Infinity] for no limit.
 * @param anchorEnd show the newest end of overflowing content (true) or its start.
 * @param animateHeight glide the window's own height too (when nothing around it animates it).
 * @param hiddenAbovePx content above the drawn child that is not drawn (a live code block draws only
 *   its newest lines): growth there glides like growth of the child.
 * @param mode when it changes the window starts afresh at its target instead of gliding to it
 *   (other content, or the other end).
 * @param topFade how far the content fades out under the top edge once it overflows.
 * @param fadeColor the colour the top fades into (an opaque background); unspecified fades the
 *   content itself out (works on any background, costs an offscreen layer).
 */
@Composable
internal fun GlideViewport(
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    anchorEnd: Boolean = true,
    animateHeight: Boolean = false,
    hiddenAbovePx: Float = 0f,
    mode: Any? = anchorEnd,
    topFade: Dp = 0.dp,
    fadeColor: Color = Color.Unspecified,
    content: @Composable () -> Unit,
) {
    val state = remember { GlideViewportState() }
    val reducedMotion = rememberReducedMotion()
    val glide by rememberUpdatedState(!reducedMotion)
    val glideHeight by rememberUpdatedState(animateHeight && !reducedMotion)
    LaunchedEffect(state) {
        snapshotFlow { GlideTarget(state.targetTop, state.targetHeight, state.targetMode) }
            .collect { target ->
                if (target.mode === Unmeasured) return@collect
                val first = state.appliedMode === Unmeasured
                if (first || !glide || target.mode != state.appliedMode) {
                    // A fresh start: no glide from wherever an earlier mode left the window.
                    state.top.snapTo(target.top)
                    if (first || !glideHeight) {
                        state.height.snapTo(target.height)
                    } else {
                        launch { state.height.animateTo(target.height, GlideSpring) }
                    }
                    state.appliedMode = target.mode
                } else {
                    // Each new target cancels the running glide; animateTo keeps its velocity.
                    launch { state.top.animateTo(target.top, GlideSpring) }
                    if (glideHeight) {
                        launch { state.height.animateTo(target.height, GlideSpring) }
                    } else {
                        state.height.snapTo(target.height)
                    }
                }
            }
    }
    val fadeModifier = when {
        topFade <= 0.dp -> Modifier
        fadeColor.isSpecified -> Modifier.drawWithContent {
            drawContent()
            val fade = min(topFade.toPx(), state.scrolledPx())
            if (fade >= 1f) {
                drawRect(
                    brush = Brush.verticalGradient(0f to fadeColor, 1f to fadeColor.copy(alpha = 0f), endY = fade),
                    size = Size(size.width, fade),
                )
            }
        }

        else -> Modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fade = min(topFade.toPx(), state.scrolledPx())
                if (fade >= 1f) {
                    drawRect(
                        brush = Brush.verticalGradient(0f to Color.Transparent, 1f to Color.Black, endY = fade),
                        topLeft = Offset.Zero,
                        size = Size(size.width, fade),
                        blendMode = BlendMode.DstIn,
                    )
                }
            }
    }
    // Clipped only while part of the content is out of the window, so a settled card keeps the soft
    // shadow it draws around itself.
    val clipModifier = Modifier.drawWithContent {
        if (state.clipping) clipRect { this@drawWithContent.drawContent() } else drawContent()
    }
    Layout(
        content = content,
        modifier = modifier
            .then(fadeModifier)
            .then(clipModifier),
    ) { measurables, constraints ->
        // Children keep the window's width rules (a block that fills the width still does) and
        // stack top to bottom at their full height; the window shows part of that column.
        val childConstraints = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val placeables = measurables.map { it.measure(childConstraints) }
        val childHeight = placeables.sumOf { it.height }
        val childWidth = placeables.maxOfOrNull { it.width } ?: 0
        val cap = if (maxHeight == Dp.Infinity || maxHeight == Dp.Unspecified) {
            constraints.maxHeight
        } else {
            min(maxHeight.roundToPx(), constraints.maxHeight)
        }
        val targetHeight = min(childHeight, cap)
        val targetTop = hiddenAbovePx + if (anchorEnd) (childHeight - targetHeight).toFloat() else 0f
        // Read by the glide effect only (never by this layout), so writing here cannot loop.
        state.targetTop = targetTop
        state.targetHeight = targetHeight.toFloat()
        state.targetMode = mode
        val measured = state.appliedMode !== Unmeasured
        val height = if (measured && animateHeight && !reducedMotion) {
            state.height.value.roundToInt()
        } else {
            targetHeight
        }.coerceIn(constraints.minHeight, constraints.maxHeight)
        val width = childWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
        layout(width, height) {
            // Until this mode's first target is applied, sit at the target (no glide in from 0).
            val top = if (state.appliedMode == mode) state.top.value else targetTop
            val y = glideOffset(hiddenAbovePx = hiddenAbovePx, top = top, height = height, childHeight = childHeight)
            state.shownTop = hiddenAbovePx - y
            state.clipping = y < 0 || childHeight > height || childWidth > width
            var childY = y
            placeables.forEach { placeable ->
                placeable.place(0, childY)
                childY += placeable.height
            }
        }
    }
}

/**
 * Where the drawn child sits in the window: [top] is the window's top in content px, the child
 * starts [hiddenAbovePx] into the content. The window never shows past either end of the child (a
 * glide larger than what is drawn closes at once rather than showing a gap).
 */
internal fun glideOffset(hiddenAbovePx: Float, top: Float, height: Int, childHeight: Int): Int {
    val y = (hiddenAbovePx - top).roundToInt()
    val lowest = min(0, height - childHeight)
    return y.coerceIn(lowest, 0)
}

private object Unmeasured

private data class GlideTarget(val top: Float, val height: Float, val mode: Any?)

@Stable
private class GlideViewportState {
    var targetTop by mutableFloatStateOf(0f)
    var targetHeight by mutableFloatStateOf(0f)
    var targetMode by mutableStateOf<Any?>(Unmeasured)
    var appliedMode by mutableStateOf<Any?>(Unmeasured)
    val top = Animatable(0f)
    val height = Animatable(0f)

    /** The window's top in content px, as last placed (plain: draw reads it after placement). */
    var shownTop = 0f

    /** Part of the content is outside the window (set by placement, read by draw). */
    var clipping by mutableStateOf(false)

    /** How much content lies above the top edge, for the fade. */
    fun scrolledPx(): Float {
        // Reading the animated value ties the fade's draw to the glide's frames.
        val glidePx = top.value
        return if (glidePx.isNaN()) 0f else shownTop.coerceAtLeast(0f)
    }
}
