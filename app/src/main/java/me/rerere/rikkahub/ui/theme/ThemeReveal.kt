package me.rerere.rikkahub.ui.theme

import android.util.Log
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot
import kotlin.math.max

/**
 * A theme switch that pours: the screen as it was is held over the app while the new theme
 * composes beneath it, then a circle of the new look floods out from where he tapped.
 *
 * RouteActivity's root draws through [themeReveal], which keeps the last frame in a
 * GraphicsLayer (a display list, so nearly free) and draws the held frame over the app with a
 * growing hole. A page calls [pour] around the settings change.
 */
@Stable
class ThemeRevealState internal constructor(internal val layer: GraphicsLayer) {
    internal var held by mutableStateOf<ImageBitmap?>(null)
        private set
    internal var center by mutableStateOf(Offset.Zero)
        private set
    internal val reach = Animatable(0f)

    /** The scheme the root last composed with; a new one means the change has landed. */
    private val scheme = MutableStateFlow<ColorScheme?>(null)
    private var pouring = false

    internal fun composed(colorScheme: ColorScheme) {
        scheme.value = colorScheme
    }

    /**
     * Applies [change] (a theme setting) and pours the new look out from [origin], in root
     * coordinates, over [spec]. With [instant] (animations off), or while a pour is running,
     * the change simply applies.
     */
    suspend fun pour(origin: Offset, instant: Boolean, spec: FiniteAnimationSpec<Float>, change: () -> Unit) {
        if (instant || pouring) {
            change()
            return
        }
        pouring = true
        try {
            val before = scheme.value
            held = try {
                layer.toImageBitmap()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No frame to hold (a layer not drawn yet): the theme just changes.
                Log.w(TAG, "could not hold the frame for the theme pour", e)
                null
            }
            center = origin
            reach.snapTo(0f)
            change()
            if (held == null) return
            // The setting goes through the store; wait for the new scheme to compose and draw
            // under the held frame before opening the hole.
            withTimeoutOrNull(SETTLE_TIMEOUT_MS) { scheme.first { it != null && it !== before } }
            withFrameNanos { }
            withFrameNanos { }
            reach.animateTo(1f, spec)
        } finally {
            held = null
            pouring = false
        }
    }

    private companion object {
        const val TAG = "ThemeReveal"
        const val SETTLE_TIMEOUT_MS = 900L
    }
}

/** Null outside RouteActivity (previews, tests): pages then just apply the change. */
val LocalThemeReveal = staticCompositionLocalOf<ThemeRevealState?> { null }

@Composable
fun rememberThemeRevealState(): ThemeRevealState {
    val layer = rememberGraphicsLayer()
    return remember(layer) { ThemeRevealState(layer) }
}

/**
 * The root of the app: records each frame into the reveal's layer, draws it, and while a pour
 * runs draws the held old frame on top with a circle cut out of it. Reports the scheme it
 * composed with, so a pour knows when the new theme is on screen.
 */
@Composable
fun Modifier.themeReveal(state: ThemeRevealState): Modifier {
    val colorScheme = MaterialTheme.colorScheme
    SideEffect { state.composed(colorScheme) }
    return drawWithContent {
        state.layer.record { this@drawWithContent.drawContent() }
        drawLayer(state.layer)
        val held = state.held ?: return@drawWithContent
        val c = state.center
        val farthest = max(
            max(hypot(c.x, c.y), hypot(size.width - c.x, c.y)),
            max(hypot(c.x, size.height - c.y), hypot(size.width - c.x, size.height - c.y)),
        )
        val radius = farthest * state.reach.value
        val hole = Path().apply { addOval(Rect(c, radius)) }
        clipPath(hole, clipOp = ClipOp.Difference) { drawImage(held) }
    }
}

/** The last place a finger went down on an element, in root coordinates. */
class PressPoint {
    var value: Offset = Offset.Zero
        internal set
}

/** Keeps [point] at the spot of each touch on this element; the touch goes on to the element. */
@Composable
fun Modifier.trackPress(point: PressPoint): Modifier {
    val topLeft = remember { arrayOf(Offset.Zero) }
    return this
        .onGloballyPositioned { topLeft[0] = it.positionInRoot() }
        .pointerInput(point) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                point.value = topLeft[0] + down.position
            }
        }
}
