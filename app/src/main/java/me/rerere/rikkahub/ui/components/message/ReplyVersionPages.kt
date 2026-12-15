package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import kotlin.math.abs

/**
 * The versions of a message as pages. Turning one (the arrows, or a sideways swipe on a reply)
 * slides the new version in from the side it lies on while the old one leaves the other way,
 * and the height eases between them instead of jumping. With reduced motion, or while a reply
 * is being written, the versions swap at once.
 *
 * The swipe is only taken when it is clearly sideways and there is a version that way: an
 * upward or downward drag stays the list's scroll, a drag from the left screen edge stays the
 * drawer's and the system back gesture's, and a drag toward no version is left to the drawer.
 */
@Composable
internal fun ReplyVersionPages(
    index: Int,
    count: Int,
    alignEnd: Boolean,
    animate: Boolean,
    swipeEnabled: Boolean,
    onTurn: (Int) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (page: Int) -> Unit,
) {
    if (!pagesVersions(count)) {
        // One version, the usual case: no transition, no size animation and no swipe to carry.
        VersionPage(index, alignEnd, modifier.fillMaxWidth(), content)
        return
    }
    val reducedMotion = rememberReducedMotion()
    val haptics = rememberAppHaptics()
    val scope = rememberCoroutineScope()
    val drag = remember { Animatable(0f) }
    // Where the message starts on screen: the swipe leaves the screen edge to the drawer.
    val leftInWindow = remember { floatArrayOf(0f) }
    val latestIndex by rememberUpdatedState(index)
    val latestCount by rememberUpdatedState(count)
    val latestOnTurn by rememberUpdatedState(onTurn)
    val latestReducedMotion by rememberUpdatedState(reducedMotion)
    val swipe = if (swipeEnabled && count > 1) {
        Modifier
            .onGloballyPositioned { leftInWindow[0] = it.positionInWindow().x }
            .pointerInput(Unit) {
            val edgeGuard = VERSION_SWIPE_EDGE_GUARD.toPx()
            val threshold = VERSION_SWIPE_THRESHOLD.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (leftInWindow[0] + down.position.x < edgeGuard) return@awaitEachGesture
                val slop = viewConfiguration.touchSlop
                var dx = 0f
                var dy = 0f
                // Decide the axis first; until then a parent that takes the move (the list) wins.
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!change.pressed || change.isConsumed) return@awaitEachGesture
                    val delta = change.positionChange()
                    dx += delta.x
                    dy += delta.y
                    if (abs(dx) < slop && abs(dy) < slop) {
                        val settled = awaitPointerEvent(PointerEventPass.Final)
                        if (settled.changes.firstOrNull { it.id == down.id }?.isConsumed == true) return@awaitEachGesture
                        continue
                    }
                    val target = versionSwipeTarget(latestIndex, latestCount, dx)
                    if (target == null || !versionSwipeClaims(dx, dy)) return@awaitEachGesture
                    change.consume()
                    break
                }
                val forward = dx < 0
                var total = dx
                var armed = false
                fun follow() {
                    // The page follows the finger, a little behind it, and never the wrong way.
                    val shown = if (forward) total.coerceAtMost(0f) else total.coerceAtLeast(0f)
                    if (!latestReducedMotion) scope.launch { drag.snapTo(shown * VERSION_SWIPE_FOLLOW) }
                    val past = versionSwipePast(total, threshold, forward)
                    // A tick as the turn arms; letting go then turns the page.
                    if (past && !armed) haptics.tick()
                    armed = past
                }
                follow()
                horizontalDrag(down.id) { change ->
                    total += change.positionChange().x
                    change.consume()
                    follow()
                }
                if (armed) {
                    versionSwipeTarget(latestIndex, latestCount, total)?.let { latestOnTurn(it) }
                }
                scope.launch {
                    drag.animateTo(0f, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow))
                }
            }
        }
            // Inside the gesture's node, so moving the page does not move what the finger measures.
            .graphicsLayer { translationX = drag.value }
    } else {
        Modifier
    }
    AnimatedContent(
        targetState = index,
        modifier = modifier
            .fillMaxWidth()
            .then(swipe),
        transitionSpec = { versionPageTransform(animate = animate && !reducedMotion) },
        contentAlignment = if (alignEnd) Alignment.TopEnd else Alignment.TopStart,
        label = "replyVersion",
    ) { page ->
        VersionPage(page, alignEnd, Modifier.fillMaxWidth(), content)
    }
}

/** A message's versions are drawn as turnable pages only when it has more than one. */
internal fun pagesVersions(count: Int): Boolean = count > 1

@Composable
private fun VersionPage(page: Int, alignEnd: Boolean, modifier: Modifier = Modifier, content: @Composable (page: Int) -> Unit) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start,
    ) {
        content(page)
    }
}

/** The version a sideways drag of [dx] turns to (left is the next one), or null when there is none that way. */
internal fun versionSwipeTarget(index: Int, count: Int, dx: Float): Int? {
    if (dx == 0f) return null
    val target = if (dx < 0) index + 1 else index - 1
    return target.takeIf { it in 0 until count }
}

/** A drag is a page turn only when it is clearly sideways: twice as far across as down. */
internal fun versionSwipeClaims(dx: Float, dy: Float): Boolean = abs(dx) > abs(dy) * 2f

/** Past the threshold in the direction the turn started. */
internal fun versionSwipePast(total: Float, threshold: Float, forward: Boolean): Boolean =
    if (forward) total <= -threshold else total >= threshold

private fun AnimatedContentTransitionScope<Int>.versionPageTransform(animate: Boolean): ContentTransform {
    if (!animate || initialState == targetState) {
        return (EnterTransition.None togetherWith ExitTransition.None) using SizeTransform(clip = false) { _, _ -> snap() }
    }
    // The next version lies to the right: it comes in from there and the old one leaves left.
    val forward = targetState > initialState
    val enter = slideInHorizontally(tween(VERSION_PAGE_MS, easing = FastOutSlowInEasing)) { width ->
        if (forward) width / 4 else -width / 4
    } + fadeIn(tween(VERSION_PAGE_MS - 80, delayMillis = 80))
    val exit = slideOutHorizontally(tween(VERSION_PAGE_MS, easing = FastOutSlowInEasing)) { width ->
        if (forward) -width / 4 else width / 4
    } + fadeOut(tween(VERSION_PAGE_MS / 2))
    return (enter togetherWith exit) using SizeTransform(clip = false) { _, _ ->
        tween(VERSION_PAGE_MS, easing = FastOutSlowInEasing)
    }
}

private const val VERSION_PAGE_MS = 300
private const val VERSION_SWIPE_FOLLOW = 0.6f
private val VERSION_SWIPE_THRESHOLD = 72.dp
private val VERSION_SWIPE_EDGE_GUARD = 32.dp
