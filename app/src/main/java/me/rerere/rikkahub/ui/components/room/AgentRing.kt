package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * What an agent's ring says (design F.2):
 *  - IDLE / DONE: a full thin ring (DONE pulses once to 1.06 when it arrives);
 *  - QUEUED: the ring at 35%;
 *  - THINKING: the ring breathes (1.6 s);
 *  - WORKING: a 110° arc orbits (1.1 s), for a tool or writing;
 *  - PASSED: no ring, the face at 45%;
 *  - FAILED: an error ring and a "!" badge;
 *  - NEEDS_YOU: an amber ring and a "!" badge;
 *  - RAISED_HAND: the ring and a ✋ badge, its width pulsing once when the hand goes up;
 *  - READY: lit, still: the ring at full strength with a soft glow inside (its finished reply is
 *    shown next).
 * With animations off everything holds still.
 */
enum class RingPresence { IDLE, DONE, QUEUED, THINKING, WORKING, PASSED, FAILED, NEEDS_YOU, RAISED_HAND, READY }

/** An agent's avatar inside a thin ring in its colour, showing where its turn stands. */
@Composable
fun AgentRing(
    ink: AgentInk?,
    modifier: Modifier = Modifier,
    presence: RingPresence = RingPresence.IDLE,
    size: Dp = 28.dp,
    ring: Dp = 2.dp,
    gap: Dp = 1.dp,
    content: @Composable () -> Unit,
) {
    val reduced = rememberReducedMotion()
    val orbiting = presence == RingPresence.WORKING && !reduced
    val breathing = presence == RingPresence.THINKING && !reduced
    val phase = if (orbiting) {
        val transition = rememberInfiniteTransition(label = "agentRingOrbit")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(ORBIT_MS, easing = LinearEasing), RepeatMode.Restart),
            label = "agentRingPhase",
        ).value
    } else {
        ORBIT_STILL
    }
    val breath = if (breathing) {
        val transition = rememberInfiniteTransition(label = "agentRingBreath")
        transition.animateFloat(
            initialValue = BREATH_LOW,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(BREATH_MS / 2, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "agentRingBreathValue",
        ).value
    } else {
        1f
    }
    // One pulse when a member finishes (scale) or raises its hand (ring width); only on a change
    // seen while on screen, so a list of finished members does not all pulse when it opens.
    val pulse = remember { Animatable(0f) }
    var seen by remember { mutableStateOf(presence) }
    LaunchedEffect(presence, reduced) {
        val changed = seen != presence
        seen = presence
        if (reduced || !changed) {
            pulse.snapTo(0f)
            return@LaunchedEffect
        }
        when (presence) {
            RingPresence.DONE -> {
                pulse.snapTo(0f)
                pulse.animateTo(1f, tween(DONE_PULSE_MS / 2))
                pulse.animateTo(0f, tween(DONE_PULSE_MS / 2))
            }
            RingPresence.RAISED_HAND -> {
                pulse.snapTo(0f)
                pulse.animateTo(1f, tween(HAND_PULSE_MS / 2))
                pulse.animateTo(0f, tween(HAND_PULSE_MS / 2))
            }
            else -> pulse.snapTo(0f)
        }
    }
    val error = MaterialTheme.colorScheme.error
    val amber = MaterialTheme.appSurfaces.warning
    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer {
                if (presence == RingPresence.DONE) {
                    val scale = 1f + DONE_SCALE * pulse.value
                    scaleX = scale
                    scaleY = scale
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (ink != null && presence != RingPresence.PASSED) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = ring.toPx()
                val inset = stroke / 2f
                val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
                fun full(color: Color, width: Float) = drawArc(
                    color = color,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = width),
                )
                when (presence) {
                    RingPresence.WORKING -> {
                        full(ink.ink.copy(alpha = TRACK_ALPHA), stroke)
                        drawArc(
                            color = ink.ink,
                            startAngle = phase - 90f,
                            sweepAngle = ARC_SWEEP,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = stroke, cap = StrokeCap.Round),
                        )
                    }
                    RingPresence.THINKING -> full(ink.ink.copy(alpha = breath), stroke * (IDLE_WIDTH + BREATH_WIDTH * breath))
                    RingPresence.QUEUED -> full(ink.ink.copy(alpha = QUEUED_ALPHA), stroke * IDLE_WIDTH)
                    RingPresence.FAILED -> full(error, stroke)
                    RingPresence.NEEDS_YOU -> full(amber, stroke)
                    RingPresence.RAISED_HAND -> full(ink.ink, stroke * (IDLE_WIDTH + HAND_WIDTH * pulse.value))
                    RingPresence.READY -> {
                        // The glow sits just inside the ring, over the gap, so nothing clips it.
                        drawArc(
                            color = ink.ink.copy(alpha = READY_GLOW_ALPHA),
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = Offset(stroke, stroke),
                            size = Size(this.size.width - stroke * 2, this.size.height - stroke * 2),
                            style = Stroke(width = stroke * 2),
                        )
                        full(ink.ink, stroke * READY_WIDTH)
                    }
                    else -> full(ink.ink, stroke * IDLE_WIDTH)
                }
            }
        }
        Box(
            modifier = Modifier
                .padding(ring + gap)
                .then(if (presence == RingPresence.PASSED) Modifier.alpha(PASSED_ALPHA) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
        if (ink != null && size >= BADGE_MIN_RING) {
            when (presence) {
                RingPresence.FAILED -> RingBadge(size, MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError, "!")
                RingPresence.NEEDS_YOU -> RingBadge(size, amber, MaterialTheme.appSurfaces.onWarning, "!")
                RingPresence.RAISED_HAND -> RingBadge(size, MaterialTheme.colorScheme.surface, ink.ink, "✋", edge = ink.ink)
                else -> Unit
            }
        }
    }
}

/** A small round badge on the ring's lower right: "!" or ✋. Decorative; the live line says it in words. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.RingBadge(
    ring: Dp,
    fill: Color,
    ink: Color,
    mark: String,
    edge: Color? = null,
) {
    val badge = (ring * BADGE_RATIO).coerceAtLeast(BADGE_MIN)
    val fontSize = with(LocalDensity.current) { (badge * 0.66f).toSp() }
    Box(
        modifier = Modifier
            .align(Alignment.BottomEnd)
            .offset(x = BADGE_NUDGE, y = BADGE_NUDGE)
            .size(badge)
            .then(if (edge != null) Modifier.border(1.dp, edge, CircleShape) else Modifier)
            .background(fill, CircleShape)
            .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = mark,
            color = ink,
            fontSize = fontSize,
            lineHeight = fontSize,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private const val ORBIT_MS = 1100
private const val ARC_SWEEP = 110f
private const val ORBIT_STILL = 54f
private const val TRACK_ALPHA = 0.25f
private const val IDLE_WIDTH = 0.75f
private const val QUEUED_ALPHA = 0.35f
private const val PASSED_ALPHA = 0.45f
private const val BREATH_MS = 1600
private const val BREATH_LOW = 0.35f
private const val BREATH_WIDTH = 0.35f
private const val DONE_PULSE_MS = 200
private const val DONE_SCALE = 0.06f
private const val HAND_PULSE_MS = 600
private const val HAND_WIDTH = 0.75f
private const val READY_WIDTH = 1.25f
private const val READY_GLOW_ALPHA = 0.3f
private const val BADGE_RATIO = 0.42f
private val BADGE_MIN = 10.dp
private val BADGE_MIN_RING = 20.dp
private val BADGE_NUDGE = 2.dp
