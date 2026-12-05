package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState

/** The empty chat's orb: drawn at this size, and flown at it (scaled down to the working slot). */
internal val JourneyOrbSize = 44.dp

/** The working slot under a question being answered (the loader's orb). */
internal val JourneySlotSize = 28.dp

/** How long the orb takes to glide from the greeting to the working slot. */
internal const val ORB_FLIGHT_MS = 560

/** How long the orb takes to dissolve when the first word lands. */
internal const val ORB_DISSOLVE_MS = 260

/** Past this share of the flight the orb starts working (its ring turns on). */
private const val WORKING_FROM = 0.55f

/**
 * Whether the greeting going away may carry the orb to the reply's working slot: it was on screen
 * and now is not, the journey is on (no reduced motion, the orb is the working mark, not a room)
 * and the greeting's orb had been placed. The flight then waits [ORB_SEND_WAIT_MS] for the turn to
 * start: only a send flies.
 */
internal fun orbJourneyArmed(wasGreeting: Boolean, greeting: Boolean, enabled: Boolean, heroPlaced: Boolean): Boolean =
    enabled && wasGreeting && !greeting && heroPlaced

/** How long the greeting's leaving waits for the turn it should belong to. */
internal const val ORB_SEND_WAIT_MS = 400L

/**
 * Where the orb is [t] (0..1) of the way from [from] to [to]: across a little faster than down,
 * so it glides on a soft curve rather than a straight line, and shrinking to the slot's size.
 */
internal fun orbFlightRect(from: Rect, to: Rect, t: Float): Rect {
    val p = t.coerceIn(0f, 1f)
    val across = FastOutSlowInEasing.transform(p)
    val down = FlightDownEasing.transform(p)
    val width = lerp(from.width, to.width, across)
    val height = lerp(from.height, to.height, across)
    val left = lerp(from.left, to.left, across)
    val top = lerp(from.top, to.top, down)
    return Rect(left, top, left + width, top + height)
}

/** The dissolve [t] (0..1) of the way through: (alpha, scale). It fades as it shrinks into the caret. */
internal fun orbDissolve(t: Float): Pair<Float, Float> {
    val p = t.coerceIn(0f, 1f)
    return (1f - p) to lerp(1f, 0.55f, FastOutSlowInEasing.transform(p))
}

private val FlightDownEasing = CubicBezierEasing(0.5f, 0f, 0.2f, 1f)

/** What the journey's orb is doing. */
internal enum class OrbJourneyPhase { IDLE, FLYING, DISSOLVING }

/**
 * The signature orb: one object that rests above the empty chat's greeting, glides into the
 * reply's working slot when he sends, and dissolves when the first word lands. The two ends live
 * in the message list, whose rows have no exit transition (a shared element needs one), so the
 * flight is drawn over the list from both ends' measured bounds, and the slot's own orb hides
 * while it is in the air.
 */
@Stable
internal class OrbJourney {
    /** The list's frame, in root coordinates; the orb is drawn relative to it. */
    var frameOrigin: Offset = Offset.Zero

    /** Where the greeting's orb was last placed (root coordinates); kept after the greeting leaves. */
    var heroRect: Rect? = null

    /** The working slot while it is on screen, and where it was last. */
    private var slotCoordinates: LayoutCoordinates? = null
    private var lastSlotRect: Rect? = null

    var phase by mutableStateOf(OrbJourneyPhase.IDLE)
        private set

    private var from: Rect = Rect.Zero
    private val progress = Animatable(0f)
    private val dissolve = Animatable(0f)

    /** The slot's own orb is hidden while this one stands in for it. */
    val hidesSlot: Boolean get() = phase != OrbJourneyPhase.IDLE

    /** Whether the slot has been on screen during this turn (there is something to dissolve). */
    val slotSeen: Boolean get() = lastSlotRect != null

    fun placeFrame(coordinates: LayoutCoordinates) {
        frameOrigin = coordinates.positionInRoot()
    }

    fun placeHero(coordinates: LayoutCoordinates) {
        heroRect = coordinates.rectInRoot()
    }

    fun placeSlot(coordinates: LayoutCoordinates) {
        slotCoordinates = coordinates
        lastSlotRect = coordinates.rectInRoot()
    }

    /** A new turn: the slot of the last one is forgotten. */
    fun forgetSlot() {
        slotCoordinates = null
        lastSlotRect = null
    }

    private fun slotNow(): Rect? {
        val live = slotCoordinates?.takeIf { it.isAttached }?.rectInRoot()?.takeIf { it.width > 0f }
        if (live != null) lastSlotRect = live
        return live ?: lastSlotRect
    }

    /**
     * Flies from the greeting to the slot, following the slot while the list moves under it. When
     * [firstWordLanded] by the time it arrives, it dissolves there instead of handing over.
     */
    suspend fun fly(firstWordLanded: () -> Boolean) {
        val start = heroRect ?: return
        from = start
        dissolve.snapTo(0f)
        progress.snapTo(0f)
        phase = OrbJourneyPhase.FLYING
        try {
            progress.animateTo(1f, tween(ORB_FLIGHT_MS, easing = LinearEasing))
            if (firstWordLanded()) {
                phase = OrbJourneyPhase.DISSOLVING
                dissolve.animateTo(1f, tween(ORB_DISSOLVE_MS, easing = LinearEasing))
            }
        } finally {
            // Landed, dissolved, or cut short (the chat changed): the slot shows its own orb again.
            phase = OrbJourneyPhase.IDLE
        }
    }

    /** The first word landed: the slot's orb dissolves where it last stood. */
    suspend fun dissolveAtSlot() {
        val at = slotNow() ?: return
        from = at
        progress.snapTo(1f)
        dissolve.snapTo(0f)
        phase = OrbJourneyPhase.DISSOLVING
        try {
            dissolve.animateTo(1f, tween(ORB_DISSOLVE_MS, easing = LinearEasing))
        } finally {
            phase = OrbJourneyPhase.IDLE
            forgetSlot()
        }
    }

    /** Where the orb is drawn this frame (root coordinates), its alpha and its extra scale. */
    fun frame(): Triple<Rect, Float, Float> {
        val target = slotNow() ?: from
        val rect = orbFlightRect(from, target, progress.value)
        val (alpha, scale) = if (phase == OrbJourneyPhase.DISSOLVING) orbDissolve(dissolve.value) else 1f to 1f
        return Triple(rect, alpha, scale)
    }

    /** Whether the orb in the air shows its working ring yet. */
    val working: Boolean get() = progress.value > WORKING_FROM || phase == OrbJourneyPhase.DISSOLVING
}

/** The node's own bounds in root coordinates, unclipped (a row half off screen keeps its size). */
private fun LayoutCoordinates.rectInRoot(): Rect = Rect(positionInRoot(), size.toSize())

/**
 * The orb in the air, drawn over the list in [journey]'s frame. Nothing is composed while the
 * journey rests; while it runs only the layer moves, frame by frame.
 */
@Composable
internal fun OrbJourneyOverlay(journey: OrbJourney, modifier: Modifier = Modifier) {
    if (journey.phase == OrbJourneyPhase.IDLE) return
    val working by remember(journey) { derivedStateOf { journey.working } }
    Box(modifier) {
        AxonOrb(
            state = if (working) OrbState.WORKING else OrbState.IDLE,
            size = JourneyOrbSize,
            modifier = Modifier.graphicsLayer {
                val (rect, fade, shrink) = journey.frame()
                val full = JourneyOrbSize.toPx()
                val s = rect.width / full * shrink
                // Shrinks about the rect's centre, so a dissolve sinks into where the orb was.
                translationX = rect.left - journey.frameOrigin.x + (rect.width - full * s) / 2f
                translationY = rect.top - journey.frameOrigin.y + (rect.height - full * s) / 2f
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(0f, 0f)
                alpha = fade
            },
        )
    }
}

/** Places [journey]'s frame on the box the overlay is drawn in. */
internal fun Modifier.orbJourneyFrame(journey: OrbJourney): Modifier =
    this.onGloballyPositioned { journey.placeFrame(it) }
