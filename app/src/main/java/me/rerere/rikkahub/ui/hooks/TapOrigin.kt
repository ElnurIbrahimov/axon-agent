package me.rerere.rikkahub.ui.hooks

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo

/**
 * A touched card or row: where the finger landed ([origin], a share of the window), the
 * element's own bounds as shares of the window (null when unknown) and its corner radius in
 * pixels. The page it opens grows out of [bounds] (a container transform) and shrinks back
 * into them on Back.
 */
data class TapSpot(
    val origin: TransformOrigin,
    val bounds: Rect? = null,
    val cornerPx: Float = 0f,
)

/**
 * Where the owner last touched a row or card, so the page it opens can grow out of that spot
 * (and shrink back into it on Back). A touch is only good for a moment: a page opened some
 * other way slides in as usual.
 */
object TapOrigin {
    private const val FRESH_MS = 700L

    @Volatile private var last: TapSpot? = null
    @Volatile private var atMs = 0L

    fun record(origin: TransformOrigin, nowMs: Long = System.currentTimeMillis()) = record(TapSpot(origin), nowMs)

    fun record(spot: TapSpot, nowMs: Long = System.currentTimeMillis()) {
        last = spot
        atMs = nowMs
    }

    /** Spots of the pages opened by a touch, by the back stack size they made. */
    private val opened = HashMap<Int, TapSpot>()

    /** When the push to a stack size was decided: later asks for it get the same answer. */
    private val decidedAt = HashMap<Int, Long>()

    private const val SAME_PUSH_MS = 1_000L

    /** How long a page has to pick up the card it is morphing from or into. */
    private const val CLAIM_MS = 1_000L

    private var pendingEnter: TapSpot? = null
    private var pendingEnterAt = 0L
    private var pendingExit: TapSpot? = null
    private var pendingExitAt = 0L

    /**
     * The touch that opened the page now pushed to [stackSize], if it was just now. Navigation
     * asks this more than once per push (for the page coming in and the one going out); every
     * ask in that moment gets the same answer.
     */
    fun takeForPush(stackSize: Int, nowMs: Long = System.currentTimeMillis()): TransformOrigin? =
        spotForPush(stackSize, nowMs)?.origin

    /** [takeForPush] with the whole spot; a spot with bounds is also left for the new page to claim. */
    fun spotForPush(stackSize: Int, nowMs: Long = System.currentTimeMillis()): TapSpot? = synchronized(opened) {
        val fresh = last?.takeIf { nowMs - atMs <= FRESH_MS }
        if (fresh != null) {
            last = null
            opened[stackSize] = fresh
            decidedAt[stackSize] = nowMs
            opened.keys.removeAll { it > stackSize }
            if (fresh.bounds != null) {
                pendingEnter = fresh
                pendingEnterAt = nowMs
            }
            return fresh
        }
        if (decidedAt[stackSize]?.let { nowMs - it <= SAME_PUSH_MS } == true) return opened[stackSize]
        opened.remove(stackSize)
        decidedAt[stackSize] = nowMs
        opened.keys.removeAll { it > stackSize }
        return null
    }

    /** The spot the page leaving [stackSizeBeforePop] grew from, to shrink back into. */
    fun takeForPop(stackSizeBeforePop: Int): TransformOrigin? = spotForPop(stackSizeBeforePop)?.origin

    /** [takeForPop] with the whole spot; one with bounds is left for the leaving page to claim. */
    fun spotForPop(stackSizeBeforePop: Int, nowMs: Long = System.currentTimeMillis()): TapSpot? = synchronized(opened) {
        // A later push to this size decides afresh.
        decidedAt.remove(stackSizeBeforePop)
        val spot = opened[stackSizeBeforePop]
        if (spot?.bounds != null) {
            pendingExit = spot
            pendingExitAt = nowMs
        }
        spot
    }

    /** For the page composed by a push just now: the card it grows out of, handed out once. */
    fun claimEnter(nowMs: Long = System.currentTimeMillis()): TapSpot? = synchronized(opened) {
        val spot = pendingEnter?.takeIf { nowMs - pendingEnterAt <= CLAIM_MS }
        pendingEnter = null
        spot
    }

    /**
     * For the page a plain Back is taking away just now: the card to shrink into, handed out
     * once. A predictive back never leaves one, so that page shrinks and rounds instead.
     */
    fun claimExit(nowMs: Long = System.currentTimeMillis()): TapSpot? = synchronized(opened) {
        val spot = pendingExit?.takeIf { nowMs - pendingExitAt <= CLAIM_MS }
        pendingExit = null
        spot
    }
}

/**
 * Records touches on this element for [TapOrigin]: the touch point, the element's bounds and,
 * from [shape], its corner, so the page it opens can grow out of it. The touch itself goes on
 * to the element.
 */
@Composable
fun Modifier.recordTapOrigin(shape: Shape? = null): Modifier {
    val window = LocalWindowInfo.current.containerSize
    // A plain holder, not state: the bounds are read only when a finger lands.
    val bounds = remember { arrayOf(Rect.Zero) }
    return this
        .onGloballyPositioned { bounds[0] = it.boundsInWindow() }
        .pointerInput(window, shape) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (window.width > 0 && window.height > 0) {
                    val box = bounds[0]
                    val at = box.topLeft + down.position
                    val w = window.width.toFloat()
                    val h = window.height.toFloat()
                    val corner = (shape as? CornerBasedShape)?.topStart?.toPx(box.size, this) ?: 0f
                    TapOrigin.record(
                        TapSpot(
                            origin = TransformOrigin((at.x / w).coerceIn(0f, 1f), (at.y / h).coerceIn(0f, 1f)),
                            bounds = if (box.isEmpty) null else Rect(box.left / w, box.top / h, box.right / w, box.bottom / h),
                            cornerPx = corner,
                        ),
                    )
                }
            }
        }
}
