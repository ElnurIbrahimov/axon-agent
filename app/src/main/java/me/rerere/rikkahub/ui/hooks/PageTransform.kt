package me.rerere.rikkahub.ui.hooks

import androidx.activity.BackEventCompat
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.ui.LocalNavAnimatedContentScope
import me.rerere.rikkahub.ui.theme.AppMotion

// One length for the timed page motions (Material's container transform runs 300ms). They are
// equal on purpose: a predictive back seeks every one of them with the same swipe progress, so
// a longer one would leave the others finished early.

/** A page growing out of a card, and a page settling in under PageFrame. */
internal const val PAGE_MS = 300

/** A plain Back, and the shrink back into a card. */
internal const val PAGE_POP_MS = 300

/** Predictive back: timed, so the swipe's progress maps straight onto it. */
internal const val PREDICTIVE_MS = 300

/** A leaving page's corners round to this, so it reads as a sheet of paper lifted off the stack. */
private val PageCornerRadius = 28.dp

/**
 * The page transitions, one set for the whole app (RouteActivity's NavDisplay). [motion]
 * supplies the springs; with animations off every change is instant.
 */
class PageTransitions(private val motion: AppMotion) {

    private val none: ContentTransform get() = EnterTransition.None togetherWith ExitTransition.None

    /** A page pushed on top slides in; the one below drifts a quarter left and dims. */
    fun push(): ContentTransform = if (motion.reduced) none else {
        slideInHorizontally(motion.page()) { it } togetherWith
            (slideOutHorizontally(motion.page()) { -it / 4 } + fadeOut(motion.effects(), targetAlpha = 0.6f))
    }

    /** Back is the exact reverse of a push. */
    fun pop(): ContentTransform = if (motion.reduced) none else {
        (slideInHorizontally(motion.page()) { -it / 4 } + fadeIn(motion.effects(), initialAlpha = 0.6f)) togetherWith
            slideOutHorizontally(motion.page()) { it }
    }

    /** Chat to chat: a quiet crossfade. */
    fun crossfade(): ContentTransform = if (motion.reduced) none else {
        fadeIn(motion.effects()) togetherWith fadeOut(motion.effects())
    }

    /**
     * A page opened by a touch. With the card's bounds it is a container transform: the page
     * grows out of the card (PageFrame clips it) while it fades up; without them it grows out
     * of the touch point.
     */
    fun pushFrom(stackSize: Int): ContentTransform {
        val spot = TapOrigin.spotForPush(stackSize) ?: return push()
        if (motion.reduced) return none
        return if (spot.bounds != null) {
            fadeIn(tween(PAGE_MS / 2, easing = AppMotion.EmphasizedDecelerate)) togetherWith
                fadeOut(tween(PAGE_MS), targetAlpha = 0.5f)
        } else {
            (scaleIn(tween(PAGE_MS, easing = AppMotion.EmphasizedDecelerate), initialScale = 0.86f, transformOrigin = spot.origin) +
                fadeIn(tween(PAGE_MS / 2))) togetherWith fadeOut(tween(PAGE_MS / 2), targetAlpha = 0.4f)
        }
    }

    /** Back into the card a page grew from: it shrinks into it and dissolves at the end. */
    fun popInto(stackSizeBeforePop: Int): ContentTransform {
        val spot = TapOrigin.spotForPop(stackSizeBeforePop) ?: return pop()
        if (motion.reduced) return none
        return if (spot.bounds != null) {
            fadeIn(tween(PAGE_POP_MS), initialAlpha = 0.5f) togetherWith
                fadeOut(tween(durationMillis = PAGE_POP_MS / 3, delayMillis = PAGE_POP_MS * 2 / 3))
        } else {
            fadeIn(tween(PAGE_POP_MS), initialAlpha = 0.4f) togetherWith
                (scaleOut(tween(PAGE_POP_MS, easing = AppMotion.EmphasizedAccelerate), targetScale = 0.86f, transformOrigin = spot.origin) +
                    fadeOut(tween(PAGE_POP_MS * 2 / 3)))
        }
    }

    /**
     * The predictive back gesture: the page shrinks to 90% and drifts toward the side the thumb
     * moves to (PageFrame rounds its corners), then lets go. Timed and linear, so the page sits
     * exactly where the gesture's progress puts it.
     */
    fun predictiveBack(swipeEdge: Int): ContentTransform {
        if (motion.reduced) return none
        val toLeft = swipeEdge == BackEventCompat.EDGE_RIGHT
        val linear = tween<Float>(PREDICTIVE_MS, easing = LinearEasing)
        val leaving = scaleOut(linear, targetScale = 0.9f) +
            slideOutHorizontally(tween(PREDICTIVE_MS, easing = LinearEasing)) { width -> if (toLeft) -width / 20 else width / 20 } +
            fadeOut(
                keyframes {
                    durationMillis = PREDICTIVE_MS
                    1f at PREDICTIVE_MS * 3 / 4
                    0f at PREDICTIVE_MS
                },
            )
        val below = fadeIn(linear, initialAlpha = 0.7f) + scaleIn(linear, initialScale = 0.96f)
        return below togetherWith leaving
    }
}

/**
 * The shape a moving page is clipped to. With a [card] (bounds as shares of the page) the clip
 * runs from the card's rectangle and corner at [progress] 0 to the whole page at 1; without one
 * the page keeps its size and only its corners round, by [pageCornerPx] at 0.
 */
internal class PageMorphShape(
    private val card: TapSpot?,
    private val progress: Float,
    private val pageCornerPx: Float,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val rect = pageClipRect(card?.bounds, size, progress)
        val corner = pageClipCorner(card, progress, pageCornerPx)
        return Outline.Rounded(RoundRect(rect, CornerRadius(corner)))
    }
}

/** The page's clip at [progress]: from [bounds] (shares of [size]) to the whole page. */
internal fun pageClipRect(bounds: Rect?, size: Size, progress: Float): Rect {
    val full = Rect(0f, 0f, size.width, size.height)
    if (bounds == null) return full
    val start = Rect(bounds.left * size.width, bounds.top * size.height, bounds.right * size.width, bounds.bottom * size.height)
    return lerp(start, full, progress.coerceIn(0f, 1f))
}

/** The page's corner at [progress]: the card's corner (or the lifted page's) easing to square. */
internal fun pageClipCorner(card: TapSpot?, progress: Float, pageCornerPx: Float): Float =
    lerp(card?.cornerPx ?: pageCornerPx, 0f, progress.coerceIn(0f, 1f))

/**
 * Wraps every page: as it leaves, its corners round (a sheet of paper lifted off the stack); a
 * page opened from a card grows out of that card's rectangle and, on a plain Back, shrinks into
 * it again. The clip is drawn only while the page is in motion and reads the animation in the
 * draw phase, so a page at rest costs one idle layer.
 */
@Composable
internal fun PageFrame(content: @Composable () -> Unit) {
    val transition = LocalNavAnimatedContentScope.current.transition
    val reduced = rememberReducedMotion()
    // The card this page grew from, if a push composed it just now.
    val enterCard = remember { TapOrigin.claimEnter() }
    val exiting = transition.targetState == EnterExitState.PostExit
    // Latched when the exit starts: only a plain Back leaves a card to shrink into.
    val exitCard = remember(exiting) { if (exiting) TapOrigin.claimExit() else null }
    val progress = transition.animateFloat(
        transitionSpec = {
            when {
                reduced -> snap()
                targetState == EnterExitState.Visible -> tween(PAGE_MS, easing = AppMotion.EmphasizedDecelerate)
                // Settling into the card: quick at first, then easing into its place.
                exitCard != null -> tween(PAGE_POP_MS, easing = AppMotion.EmphasizedDecelerate)
                // Any other exit is linear, so a predictive back's swipe maps straight onto it.
                else -> tween(PAGE_POP_MS, easing = LinearEasing)
            }
        },
        label = "pageFrame",
    ) { state -> if (state == EnterExitState.Visible) 1f else 0f }
    val pageCornerPx = with(LocalDensity.current) { PageCornerRadius.toPx() }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = progress.value
                val leaving = transition.targetState == EnterExitState.PostExit
                val card = if (leaving) exitCard else enterCard
                // A page arriving without a card (a slide, a crossfade) stays square; a leaving
                // page rounds as it goes (a Back, the predictive back's shrink).
                if (p >= 1f || (!leaving && card == null)) {
                    clip = false
                } else {
                    shape = PageMorphShape(card, p, pageCornerPx)
                    clip = true
                }
            },
    ) {
        content()
    }
}

/** The NavDisplay decorator that puts every page in a [PageFrame]. */
fun pageFrameDecorator(): NavEntryDecorator<NavKey> = NavEntryDecorator { entry -> PageFrame { entry.Content() } }
