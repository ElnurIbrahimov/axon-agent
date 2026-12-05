package me.rerere.rikkahub.ui.modifier

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/** The press scale of a plain button-sized element (kept for callers that ask for one number). */
const val PRESSED_SCALE = 0.97f

/** The scale for a press, or none with the system's "remove animations" on. */
fun pressedScale(pressed: Boolean, reducedMotion: Boolean): Float =
    if (pressed && !reducedMotion) PRESSED_SCALE else 1f

/**
 * How far a pressed element shrinks: about 3dp off its longer side, so a wide row barely moves
 * and an icon button visibly gives (0.94 to 0.985).
 */
fun pressScaleFor(longSideDp: Float): Float =
    if (longSideDp <= 0f) PRESSED_SCALE else (1f - 3f / longSideDp).coerceIn(0.94f, 0.985f)

/**
 * Presses ease in quickly and settle back with a hint of give (no wobble), scaled to the
 * element's size. Respects the system's "remove animations".
 */
@Composable
fun Modifier.pressScale(interactionSource: InteractionSource): Modifier {
    val reduced = rememberReducedMotion()
    val pressed by interactionSource.collectIsPressedAsState()
    val progress by animateFloatAsState(
        targetValue = if (pressed && !reduced) 1f else 0f,
        animationSpec = if (pressed) {
            spring(dampingRatio = 0.9f, stiffness = 1500f)
        } else {
            spring(dampingRatio = 0.65f, stiffness = 700f)
        },
        label = "pressScale",
    )
    return this.graphicsLayer {
        if (progress != 0f) {
            val longSideDp = maxOf(size.width, size.height) / density
            val scale = 1f - (1f - pressScaleFor(longSideDp)) * progress
            scaleX = scale
            scaleY = scale
        }
    }
}
