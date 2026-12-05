package me.rerere.rikkahub.ui.overlay

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/**
 * The Axon orb in Compose: the same painter as the overlay views, so the panel's handle and
 * the floating bubbles are one object. The ring moves only while working or listening.
 * [breathing] gives a resting orb a slow breath, a soft glow swelling around the disc (the empty
 * chat's mark); it holds still with reduced motion.
 */
@Composable
fun AxonOrb(
    state: OrbState,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    /** On a light surface the working ring takes clay ink; decided from the theme when null. */
    onLight: Boolean? = null,
    breathing: Boolean = false,
) {
    val light = onLight ?: (androidx.compose.material3.MaterialTheme.colorScheme.surface.luminance() > 0.5f)
    val context = LocalContext.current
    val painter = remember(context) { OrbPainter(context) }
    val moving = state == OrbState.WORKING || state == OrbState.LISTENING
    val phase = if (moving && !remember(context) { OverlayStyle.animationsOff(context) }) {
        val transition = rememberInfiniteTransition(label = "orb")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(if (state == OrbState.LISTENING) 1_600 else 1_100, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "orb-phase",
        ).value
    } else {
        0.15f
    }
    val stillOrb = if (breathing) rememberReducedMotion() else true
    val breath = if (!stillOrb) rememberBreath() else null
    val glow = androidx.compose.material3.MaterialTheme.colorScheme.primary
    Canvas(modifier = modifier.size(size)) {
        val b = breath?.value
        if (b != null) {
            // The glow lives in the margin the painter leaves around the disc; read here, the
            // breath only redraws the orb.
            drawCircle(
                brush = Brush.radialGradient(
                    0.70f to glow.copy(alpha = 0.10f + 0.14f * b),
                    1f to glow.copy(alpha = 0f),
                    center = center,
                    radius = this.size.minDimension / 2f,
                ),
                radius = this.size.minDimension / 2f,
            )
        }
        val s = if (b != null) BREATH_MIN_SCALE + (1f - BREATH_MIN_SCALE) * b else 1f
        scale(s) {
            drawIntoCanvas { canvas -> painter.draw(canvas.nativeCanvas, this.size.minDimension, state, phase, onLight = light) }
        }
    }
}

/** The smallest the disc gets on an out-breath. */
private const val BREATH_MIN_SCALE = 0.96f

/** A slow in and out, 0 to 1 and back, about two breaths in seven seconds. */
@Composable
private fun rememberBreath(): State<Float> {
    val transition = rememberInfiniteTransition(label = "orbBreath")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1_700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "orbBreathPhase",
    )
}
