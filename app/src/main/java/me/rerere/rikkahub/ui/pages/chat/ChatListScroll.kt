package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.core.tween
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlin.math.exp

/** Following closes the gap to the end of the list with this time constant: about 63% of it per 70 ms. */
internal const val FOLLOW_GLIDE_TAU_MS = 70f

/** A gap this small counts as being at the end (half a pixel). */
internal const val FOLLOW_GAP_EPSILON_PX = 0.5f

/** A frame longer than this (a pause, a stall) moves the list no further than this one would. */
private const val MAX_GLIDE_FRAME_MS = 100f

/** With more rows than this between the screen and the end, following jumps there instead of gliding. */
private const val FOLLOW_FAR_ROWS = 5

/**
 * How far one frame of [dtMs] moves a list that is [gapPx] short of its end: an exponential ease,
 * so a line that lands is followed in a short glide, never in one snap, and a burst never overshoots.
 */
internal fun followGlideStep(gapPx: Float, dtMs: Float, tauMs: Float = FOLLOW_GLIDE_TAU_MS): Float {
    if (gapPx <= FOLLOW_GAP_EPSILON_PX) return 0f
    val dt = dtMs.coerceIn(0f, MAX_GLIDE_FRAME_MS)
    return gapPx * (1f - exp(-dt / tauMs))
}

/**
 * How far the end of the list (its last row) is below the end of the viewport, in pixels. When the
 * last row is not laid out yet, a viewport's height: enough to keep moving toward it.
 */
internal fun LazyListState.followGap(): Float {
    if (!canScrollForward) return 0f
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return 0f
    if (last.index < info.totalItemsCount - 1) return info.viewportSize.height.toFloat()
    val end = info.viewportEndOffset - info.afterContentPadding
    return (last.offset + last.size - end).toFloat().coerceAtLeast(0f)
}

private fun LazyListState.endIsFar(): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return false
    return last.index < info.totalItemsCount - FOLLOW_FAR_ROWS
}

/**
 * Keeps the end of the list in view while [active], by gliding: one `scroll` (Default priority)
 * per burst of growth, moved a share of the gap every frame. His drag (UserInput priority) cancels it
 * at once. Nothing runs and nothing is measured while the end is already in view; there is no
 * `requestScrollToItem` per frame (that re-measured the list every frame and reset every row's
 * animation). Returns whether a glide holds the scroll, so "the user is scrolling" can leave it out.
 */
@Composable
internal fun rememberFollowGlide(state: LazyListState, active: Boolean): State<Boolean> {
    val gliding = remember(state) { mutableStateOf(false) }
    LaunchedEffect(state, active) {
        if (!active) return@LaunchedEffect
        var refusals = 0
        var lastRefusalNanos = 0L
        while (true) {
            // Idle: no frames, no measures, until the end moves away from the bottom of the screen.
            snapshotFlow { !state.isScrollInProgress && state.followGap() > FOLLOW_GAP_EPSILON_PX }.first { it }
            var interrupted = false
            gliding.value = true
            try {
                // Screens away (a reply started while he read far up): one jump, then glide.
                if (state.endIsFar()) state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
                state.scroll(MutatePriority.Default) {
                    var lastNanos = withFrameNanos { it }
                    while (true) {
                        val nanos = withFrameNanos { it }
                        val gap = state.followGap()
                        if (gap <= FOLLOW_GAP_EPSILON_PX) break
                        scrollBy(followGlideStep(gap, (nanos - lastNanos) / 1_000_000f))
                        lastNanos = nanos
                    }
                }
            } catch (_: CancellationException) {
                // His drag, a jump or the pin took the scroll. Only this effect ending ends the loop:
                // otherwise wait for that scroll to finish, then follow again.
                currentCoroutineContext().ensureActive()
                interrupted = true
            } finally {
                gliding.value = false
            }
            if (interrupted) {
                snapshotFlow { state.isScrollInProgress }.first { !it }
                // Never retry in the same frame: a holder that keeps the list without showing a
                // scroll in progress made this loop spin on the main thread (an ANR on his phone).
                // One try a frame at most, and a short rest after a run of refusals.
                refusals = if (System.nanoTime() - lastRefusalNanos < REFUSAL_WINDOW_NANOS) refusals + 1 else 1
                lastRefusalNanos = System.nanoTime()
                withFrameNanos { }
                if (refusals >= REFUSALS_BEFORE_REST) {
                    delay(REFUSAL_REST_MS)
                    refusals = 0
                }
            }
        }
    }
    return gliding
}

/** Refusals closer together than this count as a run. */
private const val REFUSAL_WINDOW_NANOS = 500_000_000L

/** After this many refusals in a run the glide rests a moment before trying again. */
private const val REFUSALS_BEFORE_REST = 4

private const val REFUSAL_REST_MS = 400L

/** What one layout of a pinned turn means: the room under the answer, and whether to put the question back. */
internal data class PinHold(val roomPx: Int, val reanchor: Boolean)

/**
 * [topOffset] is the pinned question's offset (0 = at the top), [contentEnd] where the last row
 * above the spacer ends, [viewportSpan] the height the rows can fill. The room is what the screen
 * still needs under the answer. The question is put back at the top once, only when it slid down
 * (content above the spacer shrank faster than the spacer could follow and the list back-filled):
 * it was at the top in the last layout, the pin [holding] (pinned, nobody scrolling) and the answer
 * still fits.
 */
internal fun pinHold(topOffset: Int, contentEnd: Int, viewportSpan: Int, holding: Boolean, wasAtTop: Boolean): PinHold {
    val room = (viewportSpan - (contentEnd - topOffset)).coerceAtLeast(0)
    return PinHold(roomPx = room, reanchor = holding && wasAtTop && topOffset > 0 && room > 0)
}

/**
 * Keeps the room under a pinned question exactly what the screen needs (as the answer grows the
 * spacer shrinks by as much, so nothing moves), plus [slackPx] while the pin holds and the answer
 * still fits, so a block that shrinks at once does not drag the question down. If it slides down
 * anyway it is put back. [onRoom] gets the room and the slack (the spacer is their sum).
 */
@Composable
internal fun PinHoldEffect(
    state: LazyListState,
    pinKey: Any?,
    spacerKey: Any,
    follow: FollowState,
    slackPx: Int,
    onRoom: (roomPx: Int, slackPx: Int) -> Unit,
) {
    val latestOnRoom by rememberUpdatedState(onRoom)
    val latestSlack by rememberUpdatedState(slackPx)
    LaunchedEffect(state, pinKey, spacerKey, follow) {
        val pinned = pinKey ?: return@LaunchedEffect
        var wasAtTop = false
        snapshotFlow { state.layoutInfo to follow.pinned }.collect { (info, holdingPin) ->
            val top = info.visibleItemsInfo.firstOrNull { it.key == pinned } ?: return@collect
            val lastContent = info.visibleItemsInfo.lastOrNull { it.key != spacerKey } ?: return@collect
            val hold = pinHold(
                topOffset = top.offset,
                contentEnd = lastContent.offset + lastContent.size,
                viewportSpan = info.viewportEndOffset - info.afterContentPadding - info.viewportStartOffset,
                holding = holdingPin && !state.isScrollInProgress,
                wasAtTop = wasAtTop,
            )
            wasAtTop = top.offset <= 0
            latestOnRoom(hold.roomPx, if (holdingPin && hold.roomPx > 0) latestSlack else 0)
            if (hold.reanchor) state.requestScrollToItem(top.index, 0)
        }
    }
}

/**
 * A message row fades in where it lands, and that is all. No placement spring: when a row above
 * changed height (a long reply finishing its parse, an image loading) the rows below slid over its
 * text for half a second, the "Yesterday" chip drawn across a paragraph. No fade-out either: a
 * removed row fading in place sat over the rows that closed up under it.
 */
internal fun Modifier.chatRowAnimation(scope: LazyItemScope): Modifier = with(scope) {
    this@chatRowAnimation.animateItem(fadeInSpec = tween(220), placementSpec = null, fadeOutSpec = null)
}
