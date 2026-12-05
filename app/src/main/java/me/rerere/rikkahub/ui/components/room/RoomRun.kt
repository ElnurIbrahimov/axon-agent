package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.ui.components.ui.Tooltip

/** A member's face in the gutter of its messages. */
val ROOM_FACE = 28.dp

/** The gutter left of a member's messages: its face and the gap to the words. */
val ROOM_GUTTER = 36.dp

/** Where a room message sits in its member's run of messages. */
enum class RoomRun {
    /** Not a member's words (the owner's message, a pass): no face, no name. */
    NONE,

    /** Opens a run: the member's face in the gutter and its name above the words. */
    HEAD,

    /** The same member, moments after the message above: the words only, close under it. */
    FOLLOWS,
}

/** What the list draws between a message and the one above it. Any of it starts a new run. */
data class RoomBetween(
    /** A side-talk fold row opens at this message. */
    val foldRow: Boolean = false,
    /** The message above is folded away. */
    val previousFolded: Boolean = false,
    /** A date line, or a Daily brief's dated divider. */
    val dateLine: Boolean = false,
    /** The "new replies" line. */
    val newReplies: Boolean = false,
    /** A card under the message above: a vote's tally, where the round stands. */
    val cardUnderPrevious: Boolean = false,
) {
    val any: Boolean get() = foldRow || previousFolded || dateLine || newReplies || cardUnderPrevious
}

/**
 * Where [current] sits. A member's message follows [previous] when that is the same member's,
 * moments before ([RoomText.continues]), with nothing drawn [between] them; otherwise it opens a
 * run.
 */
fun roomRunOf(previous: UIMessage?, current: UIMessage, between: RoomBetween = RoomBetween()): RoomRun = when {
    current.role != MessageRole.ASSISTANT || RoomPass.isDropped(current) -> RoomRun.NONE
    !between.any && RoomText.continues(previous, current) -> RoomRun.FOLLOWS
    else -> RoomRun.HEAD
}

/**
 * A member's message laid out as a group chat: a gutter on the left holding the member's face at
 * the top of its run ([head]), its name above the words, and the words beside the gutter. Further
 * messages in the run leave the gutter empty, so the member's words line up under its name. The
 * model is not on screen; long-press the name to read it ([modelLine]). The face stays
 * decorative: the name is what TalkBack reads, once per run. A lone dissent ([dissents]) always
 * shows its name with "dissents", and a thin rule in the accent runs down its words.
 */
@Composable
fun RoomRunRow(
    speaker: RoomPeer,
    head: Boolean,
    working: Boolean,
    answering: RoomPeer?,
    modelLine: String?,
    modifier: Modifier = Modifier,
    dissents: Boolean = false,
    content: @Composable () -> Unit,
) {
    val rule = MaterialTheme.colorScheme.primary
    Row(modifier = modifier.fillMaxWidth()) {
        Box(modifier = Modifier.width(ROOM_GUTTER)) {
            if (head) {
                AgentFace(
                    peer = speaker,
                    size = ROOM_FACE,
                    presence = if (working) RingPresence.WORKING else RingPresence.IDLE,
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (head || dissents) {
                ModelInfo(modelLine) { RoomMessageHeader(speaker = speaker, answering = answering, dissents = dissents) }
            }
            if (dissents) {
                Box(
                    modifier = Modifier
                        .drawBehind {
                            drawLine(
                                color = rule,
                                start = Offset(0f, 0f),
                                end = Offset(0f, size.height),
                                strokeWidth = DISSENT_RULE.toPx(),
                            )
                        }
                        .padding(start = DISSENT_INSET),
                ) { content() }
            } else {
                content()
            }
        }
    }
}

/** The thin rule beside a lone dissent's words, and the gap to them. */
private val DISSENT_RULE = 2.dp
private val DISSENT_INSET = 10.dp

/**
 * A message from someone no longer in the room (taken out, or deleted): the same gutter, left
 * empty, and [name] in grey at the top of its run, so its words still line up and say who wrote
 * them.
 */
@Composable
fun RoomFormerRunRow(
    name: String,
    head: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Row(modifier = modifier.fillMaxWidth()) {
        Spacer(modifier = Modifier.width(ROOM_GUTTER))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (head) {
                Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.heightIn(min = ROOM_FACE)) {
                    Text(
                        text = name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            content()
        }
    }
}

/** Long-press [content] to read the model ("Claude Opus 4.5"); as is when it is not known. */
@Composable
private fun ModelInfo(modelLine: String?, content: @Composable () -> Unit) {
    if (modelLine.isNullOrBlank()) {
        content()
    } else {
        Tooltip(tooltip = { Text(modelLine) }, content = content)
    }
}
