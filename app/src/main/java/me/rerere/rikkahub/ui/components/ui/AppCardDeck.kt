package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.modifier.softShadow
import me.rerere.rikkahub.ui.theme.appSurfaces

/** Which way a deck card left: right (yes / true), left (no / not true) or up (skip). */
enum class DeckSwipe { Right, Left, Up }

/**
 * What a swipe inks on one card: the stamp for right and for left, and for up when the card can
 * be skipped (null: up does nothing). The labels double as the TalkBack actions.
 */
@Immutable
data class DeckStamps(val right: String, val left: String, val up: String? = null)

/**
 * A stack of paper index cards answered by thumb. The top card follows the finger and tilts;
 * crossing the threshold ticks, letting go flies it off and calls [onSwipe], which must remove the
 * card from [cards] or move it back (a card still on top after a moment comes back to the middle).
 * Right inks a sage stamp, left a clay one, up (when [DeckStamps.up] is set) skips. Only a
 * sideways start grabs the card, so an upward scroll over it still scrolls the page; once held it
 * moves both ways. The card's own buttons stay for TalkBack and reduced motion, and each stamp is
 * also a TalkBack action. Under reduced motion nothing tilts or flies: the card answers in place.
 */
@Composable
fun <T> AppCardDeck(
    cards: List<T>,
    key: (T) -> Any,
    stamps: (T) -> DeckStamps,
    onSwipe: (T, DeckSwipe) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit,
) {
    val top = cards.firstOrNull() ?: return
    val behind = (cards.size - 1).coerceIn(0, 2)
    val shape = MaterialTheme.shapes.large
    val paper = MaterialTheme.appSurfaces.card
    Box(modifier = modifier.fillMaxWidth().padding(bottom = (behind * DECK_EDGE).dp)) {
        // The cards behind: paper edges peeking under the top one.
        for (depth in behind downTo 1) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        translationY = (depth * DECK_EDGE).dp.toPx()
                        scaleX = 1f - depth * 0.04f
                    }
                    .softShadow(shape)
                    .clip(shape)
                    .background(paper),
            )
        }
        // Each card keeps its own drag state: a new top card starts fresh.
        androidx.compose.runtime.key(key(top)) {
            DeckTopCard(item = top, stamps = stamps(top), onSwipe = onSwipe, content = content)
        }
    }
}

private const val DECK_EDGE = 6

@Composable
private fun <T> DeckTopCard(
    item: T,
    stamps: DeckStamps,
    onSwipe: (T, DeckSwipe) -> Unit,
    content: @Composable (T) -> Unit,
) {
    val reduced = rememberReducedMotion()
    val haptics = rememberAppHaptics()
    val scope = rememberCoroutineScope()
    val swipe by rememberUpdatedState(onSwipe)
    val offset = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    // The next card rises from the stack.
    val enter = remember { Animatable(if (reduced) 1f else 0f) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    var armed by remember { mutableStateOf<DeckSwipe?>(null) }
    var gone by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!reduced) enter.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 400f))
    }

    fun commit(direction: DeckSwipe) {
        if (gone) return
        gone = true
        armed = null
        if (direction == DeckSwipe.Left) haptics.reject() else haptics.confirm()
        scope.launch {
            if (!reduced) {
                val width = cardSize.width.toFloat()
                val height = cardSize.height.toFloat()
                val target = when (direction) {
                    DeckSwipe.Right -> Offset(width * 1.5f, offset.value.y)
                    DeckSwipe.Left -> Offset(-width * 1.5f, offset.value.y)
                    DeckSwipe.Up -> Offset(offset.value.x, -height * 1.8f)
                }
                offset.animateTo(target, tween(durationMillis = 200, easing = FastOutLinearInEasing))
            }
            swipe(item, direction)
            // Still on top (moved to the back of a one-card deck, or not removed): back it comes.
            delay(RETURN_AFTER_MS)
            offset.snapTo(Offset.Zero)
            gone = false
            if (!reduced) {
                enter.snapTo(0f)
                enter.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 400f))
            }
        }
    }

    val canSkip = stamps.up != null
    val sage = MaterialTheme.appSurfaces.success
    val clay = MaterialTheme.colorScheme.primary
    val grey = MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { cardSize = it }
            .graphicsLayer {
                val width = cardSize.width.coerceAtLeast(1)
                translationX = offset.value.x
                translationY = offset.value.y + (1f - enter.value) * 10.dp.toPx()
                val lift = 0.96f + 0.04f * enter.value
                scaleX = lift
                scaleY = lift
                rotationZ = if (reduced) 0f else offset.value.x / width * MAX_TILT
                transformOrigin = TransformOrigin(0.5f, 1.2f)
            }
            .semantics {
                customActions = listOfNotNull(
                    CustomAccessibilityAction(stamps.right) { commit(DeckSwipe.Right); true },
                    CustomAccessibilityAction(stamps.left) { commit(DeckSwipe.Left); true },
                    stamps.up?.let { label -> CustomAccessibilityAction(label) { commit(DeckSwipe.Up); true } },
                )
            }
            .pointerInput(canSkip, reduced) {
                val velocity = VelocityTracker()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (gone) return@awaitEachGesture
                    velocity.resetTracking()
                    var pulled = Offset.Zero
                    val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                        change.consume()
                        pulled = Offset(over, 0f)
                    } ?: return@awaitEachGesture
                    scope.launch { offset.snapTo(pulled) }
                    drag(start.id) { change ->
                        pulled += change.positionChange()
                        change.consume()
                        velocity.addPointerInputChange(change)
                        val now = deckSwipeDecision(pulled.x, pulled.y, cardSize.width.toFloat(), cardSize.height.toFloat(), canSkip)
                        if (now != armed) {
                            if (now != null) haptics.threshold()
                            armed = now
                        }
                        scope.launch { offset.snapTo(pulled) }
                    }
                    val fling = velocity.calculateVelocity()
                    val decision = deckSwipeDecision(
                        dx = pulled.x,
                        dy = pulled.y,
                        width = cardSize.width.toFloat(),
                        height = cardSize.height.toFloat(),
                        canSkip = canSkip,
                        vx = fling.x,
                        vy = fling.y,
                    )
                    armed = null
                    if (decision != null) {
                        commit(decision)
                    } else {
                        scope.launch {
                            if (reduced) {
                                offset.snapTo(Offset.Zero)
                            } else {
                                offset.animateTo(Offset.Zero, spring(dampingRatio = 0.65f, stiffness = 500f))
                            }
                        }
                    }
                }
            },
    ) {
        content(item)
        DeckStamp(
            text = stamps.right,
            color = sage,
            rotation = -12f,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(16.dp)
                .graphicsLayer { alpha = stampShare(offset.value.x, cardSize.width.toFloat(), SIDE_THRESHOLD) },
        )
        DeckStamp(
            text = stamps.left,
            color = clay,
            rotation = 12f,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(16.dp)
                .graphicsLayer { alpha = stampShare(-offset.value.x, cardSize.width.toFloat(), SIDE_THRESHOLD) },
        )
        stamps.up?.let { label ->
            DeckStamp(
                text = label,
                color = grey,
                rotation = 0f,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(16.dp)
                    .graphicsLayer { alpha = stampShare(-offset.value.y, cardSize.height.toFloat(), UP_THRESHOLD) },
            )
        }
    }
}

@Composable
private fun DeckStamp(text: String, color: Color, rotation: Float, modifier: Modifier = Modifier) {
    val shape = MaterialTheme.shapes.small
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp),
        color = color,
        modifier = modifier
            .graphicsLayer { rotationZ = rotation }
            .clip(shape)
            .background(MaterialTheme.appSurfaces.card.copy(alpha = 0.9f))
            .border(2.dp, color, shape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** Share of the way past the threshold a pull has come (0-1); drives a stamp's ink. */
internal fun stampShare(pull: Float, extent: Float, threshold: Float): Float {
    if (extent <= 0f || pull <= 0f) return 0f
    return (pull / (extent * threshold)).coerceIn(0f, 1f)
}

/**
 * Where a drag of ([dx], [dy]) on a card of [width] x [height] lands, with the release velocity
 * ([vx], [vy], px/s): right or left past [SIDE_THRESHOLD] of the width (or a fast fling past a
 * short pull), up past [UP_THRESHOLD] of the height when [canSkip], else null (it springs back).
 */
internal fun deckSwipeDecision(
    dx: Float,
    dy: Float,
    width: Float,
    height: Float,
    canSkip: Boolean,
    vx: Float = 0f,
    vy: Float = 0f,
): DeckSwipe? {
    if (width <= 0f || height <= 0f) return null
    if (abs(dx) >= abs(dy)) {
        if (dx > width * SIDE_THRESHOLD || (dx > width * FLING_PULL && vx > FLING_VELOCITY)) return DeckSwipe.Right
        if (dx < -width * SIDE_THRESHOLD || (dx < -width * FLING_PULL && vx < -FLING_VELOCITY)) return DeckSwipe.Left
    } else if (canSkip) {
        if (dy < -height * UP_THRESHOLD || (dy < -height * FLING_PULL && vy < -FLING_VELOCITY)) return DeckSwipe.Up
    }
    return null
}

internal const val SIDE_THRESHOLD = 0.35f
internal const val UP_THRESHOLD = 0.4f
private const val FLING_PULL = 0.12f
private const val FLING_VELOCITY = 1500f
private const val MAX_TILT = 10f
private const val RETURN_AFTER_MS = 400L
