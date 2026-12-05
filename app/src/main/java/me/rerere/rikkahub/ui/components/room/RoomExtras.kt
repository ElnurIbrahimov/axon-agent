package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.rikkahub.ui.theme.AppMotion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.LockKeyhole
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import kotlin.uuid.Uuid

/** What a room message's controls can ask of the chat (null outside a room). */
@Immutable
class RoomActions(
    /** Re-ask what [UIMessage] answered, as this member instead (a new version of the reply). */
    val askAs: (UIMessage, Uuid) -> Unit,
    /** Opens the nudge box for a working member. */
    val nudge: (Uuid) -> Unit,
    /** Split decision: go with this member's option. */
    val decide: (UIMessage, Uuid, String) -> Unit,
    /** Split decision: let these members settle it. */
    val settle: (UIMessage, List<Uuid>) -> Unit,
    /** "Sum up": the host writes a short synthesis of where the room stands; null hides it. */
    val sumUp: (() -> Unit)? = null,
    /** "Hear X out": sends his message asking to hear this member out; null hides it. */
    val hearOut: ((Uuid) -> Unit)? = null,
    /** What changed the mind marked on a reply (by its id): asked once, then kept; null when it can't be told. */
    val explainChange: (suspend (Uuid) -> me.rerere.rikkahub.room.RoomMindChange.Explanation?)? = null,
    /** "Take this aside with…": opens the member choice for this reply; null hides it. */
    val takeAside: ((UIMessage) -> Unit)? = null,
    /** Opens an aside (by its conversation id) from its line; null leaves the line without "open". */
    val openAside: ((Uuid) -> Unit)? = null,
    /** Asides deleted since their line was posted: those lines have no "open". */
    val goneAsides: Set<Uuid> = emptySet(),
)

val LocalRoomActions = staticCompositionLocalOf<RoomActions?> { null }

/** On a whispered message (the owner's or the agent's answer): who alone sees it. */
@Composable
fun RoomWhisperStub(peer: RoomPeer, modifier: Modifier = Modifier) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(HugeIcons.LockKeyhole, contentDescription = null, tint = peer.ink.ink, modifier = Modifier.size(12.dp))
        Text(
            text = stringResource(R.string.room_whisper_stub, peer.name),
            style = MaterialTheme.typography.labelSmall,
            color = peer.ink.ink,
        )
    }
}

/**
 * Under the round's last answer when the agents back different options: each position and
 * "Go with Rex", or "Let them settle it". Once chosen it shrinks to what was chosen.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SplitDecisionCard(message: UIMessage, split: UIMessageAnnotation.RoomSplit, roster: RoomRoster, modifier: Modifier = Modifier) {
    val actions = LocalRoomActions.current ?: return
    val positions = split.positions.mapNotNull { p -> parse(p.member)?.let { id -> roster.peer(id)?.let { peer -> peer to p } } }
    if (positions.size < 2) return
    val decided = split.decided
    if (decided != null) {
        val chosen = parse(decided)?.let { roster.peer(it) }
        Row(modifier = modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(HugeIcons.Tick02, contentDescription = null, modifier = Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = chosen?.let { stringResource(R.string.room_split_went_with, it.name) } ?: stringResource(R.string.room_split_settling),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.room_split_title),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            positions.forEach { (peer, position) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(color = peer.ink.ink, shape = RoundedCornerShape(2.dp), modifier = Modifier
                        .width(3.dp)
                        .size(width = 3.dp, height = 28.dp)) {}
                    Column(modifier = Modifier.weight(1f)) {
                        Text(peer.name, style = MaterialTheme.typography.labelMedium, color = peer.ink.ink, fontWeight = FontWeight.SemiBold)
                        Text(position.gist, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    AppQuietButton(onClick = { actions.decide(message, peer.id, position.gist) }, accent = true) {
                        Text(stringResource(R.string.room_split_go_with, peer.name))
                    }
                }
            }
            FlowRow {
                AppQuietButton(onClick = { actions.settle(message, positions.map { it.first.id }) }) {
                    Text(stringResource(R.string.room_split_settle))
                }
            }
        }
    }
}

/**
 * Under a round where several members spoke, one quiet line on where the room stands:
 * "Agreed: Gabala · Disputed: dates (Rex vs Juno) · Waiting on: you", names in their colours.
 * Tap it for each part on its own line. Shown only on a real disagreement or after "Sum up"
 * ([roomStandingShows]); "Sum up" itself is on the round's closing line.
 */
@Composable
fun RoomStandingStrip(
    agreed: String,
    disputed: String,
    open: String,
    roster: RoomRoster,
    modifier: Modifier = Modifier,
) {
    val lines = remember(agreed, disputed, open) { roomStandingLines(agreed, disputed, open) }
    if (lines.isEmpty()) return
    var expanded by rememberSaveable(agreed, disputed, open) { mutableStateOf(false) }
    val labels = mapOf(
        StandingLine.Kind.AGREED to stringResource(R.string.room_standing_agreed),
        StandingLine.Kind.DISPUTED to stringResource(R.string.room_standing_disputed),
        StandingLine.Kind.WAITING to stringResource(R.string.room_standing_waiting),
    )
    val line = remember(lines, labels, roster) {
        inkMemberNames(lines.joinToString(" · ") { "${labels.getValue(it.kind)}: ${it.text}" }, roster)
    }
    Surface(
        onClick = { expanded = !expanded },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .animateContentSize(animationSpec = AppMotion.current.spatial())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (!expanded) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                lines.forEach { part ->
                    Text(
                        text = buildAnnotatedString {
                            withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(labels.getValue(part.kind)) }
                            append("  ")
                            append(inkMemberNames(part.text, roster))
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * On a room reply that drew on what only its speaker remembers: "From Rex's memory". Tap to see
 * which memories it used.
 */
@Composable
fun RoomMemoryChip(peer: RoomPeer, count: Int, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    if (count <= 0) return
    val body: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Icon(HugeIcons.Brain02, contentDescription = null, tint = peer.ink.ink, modifier = Modifier.size(12.dp))
            Text(
                text = pluralStringResource(R.plurals.room_memory_chip, count, peer.name, count),
                style = MaterialTheme.typography.labelSmall,
                color = peer.ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (onClick != null) {
        Surface(onClick = onClick, shape = CircleShape, color = peer.ink.wash, modifier = modifier.padding(top = 4.dp), content = body)
    } else {
        Surface(shape = CircleShape, color = peer.ink.wash, modifier = modifier.padding(top = 4.dp), content = body)
    }
}

/** A note for a working agent: it reads it at its next step, without stopping. */
@Composable
fun NudgeDialog(peer: RoomPeer, onSend: (String) -> Unit, onDismiss: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AppConfirmDialog(
        show = true,
        title = stringResource(R.string.room_nudge_title, peer.name),
        confirmText = stringResource(R.string.room_nudge_send),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { if (text.isNotBlank()) onSend(text.trim()) else onDismiss() },
        onDismiss = onDismiss,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.room_nudge_hint, peer.name), style = MaterialTheme.typography.bodyMedium)
                AppTextField(
                    value = text,
                    onValueChange = { text = it.take(NUDGE_MAX) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
    )
}

private const val NUDGE_MAX = 500

private fun parse(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (notAnId: IllegalArgumentException) {
    null
}
