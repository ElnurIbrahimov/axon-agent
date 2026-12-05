package me.rerere.rikkahub.ui.components.subagent

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.subagent.sculptParams
import me.rerere.rikkahub.ui.components.room.RingPresence
import me.rerere.rikkahub.ui.components.room.agentMonogramColors
import me.rerere.rikkahub.ui.components.ui.monogramInitial
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode

/**
 * An agent's ceramic sculpture (a teammate or a room member). Still while idle (one frame, no
 * battery cost); it moves while the agent works, for a short pulse when it comes to need him, and
 * eases to still when done. [turning] keeps a slow turn at rest (AgentFace asks for it only while
 * the face is on screen). Decorative: the name beside it is what TalkBack reads.
 */
@Composable
internal fun SculptureDisc(
    name: String,
    sculpture: TeammateFaceSource.Sculpture,
    kiln: Kiln,
    presence: RingPresence,
    size: Dp,
    modifier: Modifier = Modifier,
    turning: Boolean = false,
) {
    if (SculptureShaderSupport.available && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ShaderSculpture(name, sculpture, kiln, presence, size, modifier, turning)
    } else {
        PaintedSculpture(name, kiln, size, modifier)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun ShaderSculpture(
    name: String,
    sculpture: TeammateFaceSource.Sculpture,
    kiln: Kiln,
    presence: RingPresence,
    size: Dp,
    modifier: Modifier,
    turning: Boolean,
) {
    val dark = LocalDarkMode.current
    val reduced = rememberReducedMotion()
    val shader = SculptureShaderSupport.shader()
    val brush = remember(shader) { ShaderBrush(shader) }
    val params = remember(name, sculpture.variant) { sculptParams(name, sculpture.variant) }
    val motion = sculptureMotion(presence)
    val working = motion == SculptureMotion.TURNING
    val needsYou = motion == SculptureMotion.PULSE
    val settle: AnimationSpec<Float> = if (reduced) snap() else tween(SETTLE_MS)
    val k = animateFloatAsState(if (working) 1f else 0f, settle, label = "sculptWorking")
    val needs = animateFloatAsState(if (needsYou) 1f else 0f, settle, label = "sculptNeeds")
    val done = animateFloatAsState(if (motion == SculptureMotion.SETTLING) 1f else 0f, settle, label = "sculptDone")
    val turnsAtRest by rememberUpdatedState(turning)
    // A still angle of its own per name, so a team of idle teammates does not look stamped.
    var clock by remember(name) { mutableFloatStateOf(params[2] * 7f) }
    var turn by remember(name) { mutableFloatStateOf(params[1]) }
    // The clock integrated over the working amount: speed eases, phases never jump.
    var work by remember(name) { mutableFloatStateOf(0f) }
    // Needs-you moves for a short attention pulse, then holds still with its tint (the ring stays
    // amber): the side panel stays composed while closed, so a wait must not redraw forever.
    var needsPulse by remember { mutableStateOf(false) }
    LaunchedEffect(needsYou) {
        needsPulse = needsYou
        if (needsYou) {
            delay(NEEDS_PULSE_MS)
            needsPulse = false
        }
    }
    val active = working || needsPulse || turning
    val moving by remember(reduced, active, k, needs, done) {
        derivedStateOf { sculptureMoving(reduced, active, k.value, needs.value, done.value) }
    }
    LaunchedEffect(moving) {
        if (!moving) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            // A slow turn at rest is paced at ~24 frames a second (no frame asked for in between);
            // work, a pulse or an easing keep the full rate. The turn is timed, so speed holds.
            val wait = sculptureFrameWaitMs(needsPulse, k.value, needs.value, done.value, (System.nanoTime() - last) / 1_000_000L)
            if (wait > 0L) delay(wait)
            withFrameNanos { now ->
                val dt = ((now - last) / 1_000_000_000f).coerceAtMost(MAX_STEP_S)
                last = now
                clock += dt
                work += dt * k.value
                turn += dt * sculptureTurnSpeed(k.value, done.value, turnsAtRest)
            }
        }
    }
    val glaze = lerp(kiln.dark, kiln.light, 0.18f)
    val rim = lerp(kiln.dark, Color.White, 0.35f)
    val plate0 = if (dark) Color(0xFF302E2B) else Color(0xFFFCF8F0)
    val plate1 = if (dark) Color(0xFF1B1A18) else Color(0xFFEDE5D6)
    val smallPx = with(LocalDensity.current) { size.toPx() } <= AA_MAX_PX
    Box(
        modifier = modifier
            .size(size)
            .clearAndSetSemantics {}
            // Its own cached layer: the raymarch reruns only when a uniform changes, not on every
            // redraw of the parent (a scrolling list).
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawBehind {
                shader.setFloatUniform("uRes", this.size.width, this.size.height)
                shader.setFloatUniform("uTime", clock)
                shader.setFloatUniform("uWork", work)
                shader.setFloatUniform("uForm", sculpture.form.ordinal.toFloat())
                shader.setFloatUniform("uP", params[0], params[1], params[2], params[3])
                shader.setFloatUniform("uColA", glaze.red, glaze.green, glaze.blue)
                shader.setFloatUniform("uColB", rim.red, rim.green, rim.blue)
                shader.setFloatUniform("uK", k.value)
                shader.setFloatUniform("uNeeds", needs.value)
                shader.setFloatUniform("uDone", done.value)
                shader.setFloatUniform("uRot", turn)
                shader.setFloatUniform("uFinish", sculpture.finish.ordinal.toFloat())
                shader.setFloatUniform("uAA", if (smallPx) 1f else 0f)
                shader.setFloatUniform("uPlate0", plate0.red, plate0.green, plate0.blue)
                shader.setFloatUniform("uPlate1", plate1.red, plate1.green, plate1.blue)
                drawRect(brush)
            },
    )
}

/**
 * A teammate's own picture on a soft disc of its colour (never an empty circle while it loads).
 * If the file is gone or will not load, its sculpture instead. Decorative.
 */
@Composable
internal fun TeammatePicture(
    name: String,
    picture: TeammateFaceSource.Image,
    ink: AgentInk,
    presence: RingPresence,
    size: Dp,
    modifier: Modifier = Modifier,
    turning: Boolean = false,
) {
    var failed by remember(picture.uri) { mutableStateOf(false) }
    if (failed) {
        SculptureDisc(name, picture.fallback, ink.kiln, presence, size, modifier, turning)
    } else {
        AsyncImage(
            model = picture.uri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            onError = { failed = true },
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(agentMonogramColors(ink).first)
                .clearAndSetSemantics {},
        )
    }
}

/** Below Android 13, or if the shader did not build: a glazed disc with the initial. */
@Composable
private fun PaintedSculpture(name: String, kiln: Kiln, size: Dp, modifier: Modifier) {
    val fontSize = with(LocalDensity.current) { (size * 0.42f).toSp() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    colors = listOf(lerp(kiln.dark, Color.White, 0.35f), kiln.dark, lerp(kiln.dark, kiln.light, 0.6f)),
                    center = Offset.Unspecified,
                ),
            )
            .clearAndSetSemantics {},
    ) {
        Text(text = monogramInitial(name), color = kiln.light, fontSize = fontSize, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * Whether the frame loop runs: while the teammate is [active] (works, turns, or is in its
 * needs-you pulse), and on until the last presence change has eased out, so done slows to still
 * instead of stopping dead. A needs-you or done held at full is still. Never with reduced motion.
 */
internal fun sculptureMoving(reduced: Boolean, active: Boolean, working: Float, needs: Float, done: Float): Boolean =
    !reduced && (active || working > STILL || easing(needs) || easing(done))

private fun easing(amount: Float) = amount > STILL && amount < 1f - STILL

/**
 * How long the frame loop waits before asking for its next frame: not at all while the
 * sculpture works (any [working] amount), pulses or eases; at rest, the rest of [REST_FRAME_MS]
 * since the last frame, so 3-6 resting faces do not redraw at 60-120 Hz.
 */
internal fun sculptureFrameWaitMs(pulsing: Boolean, working: Float, needs: Float, done: Float, sinceLastMs: Long): Long =
    if (pulsing || working > STILL || easing(needs) || easing(done)) 0L else (REST_FRAME_MS - sinceLastMs).coerceIn(0L, REST_FRAME_MS)

/** How a face's sculpture moves for where its turn stands. */
enum class SculptureMotion {
    /** Nothing under way: still, or a slow turn where faces turn while on screen. */
    REST,

    /** Thinking, using a tool or writing: it turns. */
    TURNING,

    /** Needs him: a short pulse to catch his eye, then it holds still. */
    PULSE,

    /** Just finished: the turn eases back to rest. */
    SETTLING,

    /** Passed: still, and its ring dims it. */
    DIMMED,

    /** Failed: still. */
    STILL,
}

fun sculptureMotion(presence: RingPresence): SculptureMotion = when (presence) {
    RingPresence.THINKING, RingPresence.WORKING -> SculptureMotion.TURNING
    RingPresence.NEEDS_YOU -> SculptureMotion.PULSE
    RingPresence.DONE -> SculptureMotion.SETTLING
    RingPresence.PASSED -> SculptureMotion.DIMMED
    RingPresence.FAILED -> SculptureMotion.STILL
    RingPresence.IDLE, RingPresence.QUEUED, RingPresence.RAISED_HAND, RingPresence.READY -> SculptureMotion.REST
}

/**
 * How fast the sculpture turns (radians a second) for the eased [working] and [done] amounts: a
 * slow turn at rest, quicker while working. Done slows it nearly to a stop, unless [turning] (a
 * face at rest on screen): then it eases back to the slow turn.
 */
internal fun sculptureTurnSpeed(working: Float, done: Float, turning: Boolean): Float =
    (REST_TURN + WORK_TURN * working) * (1f - (if (turning) 0f else DONE_BRAKE) * done)

private const val REST_TURN = 0.25f
private const val WORK_TURN = 1.1f
private const val DONE_BRAKE = 0.8f
private const val SETTLE_MS = 700
/** ~24 frames a second for a turn at rest. */
private const val REST_FRAME_MS = 41L
/** The longest step one frame advances (a paced frame is ~41-58 ms; a hitch no more than this). */
private const val MAX_STEP_S = 0.1f
/** How long needs-you moves after it starts, to catch his eye; then it holds still. */
private const val NEEDS_PULSE_MS = 4_000L
private const val AA_MAX_PX = 240f
private const val STILL = 0.01f
