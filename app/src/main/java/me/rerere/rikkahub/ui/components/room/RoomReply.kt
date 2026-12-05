package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** The agent message a reply answers. */
@Immutable
data class RoomReplyTarget(val messageId: Uuid, val speakerId: Uuid, val snippet: String)

/**
 * Swipe a room agent's message to the right to reply to it. Drags that start right at the left
 * edge are left alone (they open the drawer), the content follows the finger at half speed,
 * and crossing the threshold ticks once. TalkBack gets the same as an action.
 */
@Composable
fun SwipeToReply(
    enabled: Boolean,
    label: String,
    ink: Color,
    onReply: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // One layout shape whether or not the swipe is on, so the message keeps its state when a
    // stream ends; the gesture reads the latest callback.
    val reply by rememberUpdatedState(onReply)
    var leftInWindow by remember { mutableFloatStateOf(0f) }
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val reduced = rememberReducedMotion()
    val density = LocalDensity.current
    val threshold = with(density) { THRESHOLD.toPx() }
    val max = with(density) { MAX_PULL.toPx() }
    val edge = with(density) { EDGE.toPx() }
    Box(
        modifier = modifier
            // Only the swipe reads where the message sits; every message of every chat used to
            // report its position on each frame of a scroll.
            .then(if (enabled) Modifier.onGloballyPositioned { leftInWindow = it.boundsInWindow().left } else Modifier)
            .then(
                if (enabled) {
                    Modifier.semantics { customActions = listOf(CustomAccessibilityAction(label) { reply(); true }) }
                } else {
                    Modifier
                },
            )
            .pointerInput(enabled, reduced) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // Drags from the screen's left edge open the drawer.
                    if (leftInWindow + down.position.x < edge) return@awaitEachGesture
                    var pulled = 0f
                    var ticked = false
                    // Only a rightward drag past the touch slop is a reply: vertical scrolling
                    // and leftward drags are left to the list.
                    val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                        if (over > 0f) {
                            change.consume()
                            pulled = over * 0.55f
                        }
                    } ?: return@awaitEachGesture
                    val dragged = horizontalDrag(start.id) { change ->
                        val delta = change.positionChange().x
                        pulled = (pulled + delta * 0.55f).coerceIn(0f, max)
                        if (pulled > 0f) change.consume()
                        if (!ticked && pulled >= threshold) {
                            ticked = true
                            haptics.threshold()
                        }
                        if (!reduced) scope.launch { offset.snapTo(pulled) }
                    }
                    if (pulled >= threshold) reply()
                    scope.launch { offset.animateTo(0f, spring(dampingRatio = 0.7f, stiffness = 600f)) }
                    if (!dragged) return@awaitEachGesture
                }
            },
    ) {
        val progress = (offset.value / threshold).coerceIn(0f, 1f)
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 4.dp)
                .size(28.dp)
                .scale(0.6f + 0.4f * progress)
                .alpha(progress)
                .clip(CircleShape)
                .background(ink.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(HugeIcons.ArrowTurnBackward, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
        }
        Box(modifier = Modifier.offset { IntOffset(offset.value.roundToInt(), 0) }) { content() }
    }
}

/** Above the composer while replying: "Replying to Rex", the quoted line, and a way out. */
@Composable
fun RoomReplyBar(target: RoomReplyTarget, peer: RoomPeer?, onClear: () -> Unit, modifier: Modifier = Modifier) {
    val ink = peer?.ink?.ink ?: MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 8.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(28.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(ink),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = buildAnnotatedString {
                    append(stringResource(R.string.room_replying_to_prefix))
                    append(" ")
                    withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold)) { append(peer?.name.orEmpty()) }
                },
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = target.snippet,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onClear) {
            Icon(
                HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.room_reply_cancel),
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** On the owner's own message: which agent it answered. */
@Composable
fun RoomReplyStub(peer: RoomPeer, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(HugeIcons.ArrowTurnBackward, contentDescription = null, tint = peer.ink.ink, modifier = Modifier.size(12.dp))
        Text(
            text = peer.name,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = peer.ink.ink,
        )
    }
}

/**
 * Brevity: a long room reply shows about its first [maxHeight] (about 8 lines), fading
 * out, with "Show all" under it. The cut is decided in the same layout pass that measures the
 * reply, so a long reply never draws whole for a frame and then jumps shorter while scrolling.
 * Where it is cut is [roomFoldCut]. A reply seen [live] here stops at the fold for good: its
 * words keep coming for a moment after the stream ends (the pacer), and a take-turns room's later
 * steps read as finished, so it must not open and then snap shut. [enabled] false lays the reply
 * out as is.
 */
@Composable
fun RoomReplyFold(
    enabled: Boolean,
    key: Any,
    maxHeight: Dp,
    modifier: Modifier = Modifier,
    /** Still arriving: streaming, or a held reply typing in. Latched: once seen, it stays. */
    live: Boolean = false,
    content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable(key) { mutableStateOf(false) }
    val density = LocalDensity.current
    val limitPx = with(density) { maxHeight.roundToPx() }
    val fadePx = with(density) { FOLD_FADE.toPx() }
    // Where the visible part ends while folded (-1: not folded). Written by the layout, read by
    // the drawing, so a change redraws without laying out again.
    val foldAt = remember { mutableIntStateOf(-1) }
    // Set by the layout the first time it sees the reply live; read only there.
    val seenLive = remember(key) { booleanArrayOf(false) }
    val folding = enabled && !expanded
    Layout(
        modifier = modifier,
        content = {
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        compositingStrategy = if (foldAt.intValue >= 0) CompositingStrategy.Offscreen else CompositingStrategy.Auto
                    }
                    .drawWithContent {
                        drawContent()
                        val end = foldAt.intValue
                        if (end >= 0) {
                            val top = (end - fadePx).coerceAtLeast(0f)
                            drawRect(
                                brush = Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = top, endY = end.toFloat()),
                                topLeft = Offset(0f, top),
                                size = Size(size.width, end - top),
                                blendMode = BlendMode.DstIn,
                            )
                            drawRect(
                                color = Color.Black,
                                topLeft = Offset(0f, end.toFloat()),
                                size = Size(size.width, (size.height - end).coerceAtLeast(0f)),
                                blendMode = BlendMode.DstOut,
                            )
                        }
                    },
            ) { content() }
            AppQuietButton(onClick = { expanded = true }) {
                Text(stringResource(R.string.room_show_all))
                Icon(
                    imageVector = HugeIcons.ArrowDown01,
                    contentDescription = null,
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .size(14.dp),
                )
            }
        },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
        val body = measurables[0].measure(loose)
        if (live) seenLive[0] = true
        val cut = if (folding) roomFoldCut(body.height, limitPx, live || seenLive[0]) else -1
        foldAt.intValue = cut
        if (cut < 0) {
            layout(body.width, body.height) { body.place(0, 0) }
        } else {
            val more = measurables[1].measure(loose.copy(minWidth = 0))
            layout(body.width, limitPx + more.height) {
                body.place(0, 0)
                more.place(0, limitPx)
            }
        }
    }
}

/**
 * Where a folding reply [height] tall is cut, or -1 when it shows whole. One that arrives ([live])
 * is cut as soon as it passes [limit], so no word is shown and then folded away. One that was
 * already settled when it came on screen (an older reply) folds only when it is more than a line
 * or two over ([FOLD_SLACK]).
 */
fun roomFoldCut(height: Int, limit: Int, live: Boolean): Int {
    val over = if (live) height > limit else height > limit * FOLD_SLACK
    return if (over) limit else -1
}

/** How much longer than the limit an already settled reply must be to fold (a line or two over is left whole). */
private const val FOLD_SLACK = 1.25f
private val FOLD_FADE = 40.dp

private val THRESHOLD = 56.dp
private val MAX_PULL = 72.dp
/** From the screen's left edge: drags that start here belong to the drawer. */
private val EDGE = 40.dp
