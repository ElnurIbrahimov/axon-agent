package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LockKeyhole
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.RoomComposer
import me.rerere.rikkahub.room.RoomComposerChip
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomOutgoing
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.theme.appSurfaces

/** The composer's armed room power: one at a time, spent by the next send, never saved. */
@Stable
class RoomComposerArm {
    var mode by mutableStateOf<RoomComposerMode?>(null)
        private set

    /** Arms [mode], replacing any other. */
    fun arm(mode: RoomComposerMode) {
        this.mode = mode
    }

    /** The ×: nothing armed; the draft stays as he typed it. */
    fun disarm() {
        mode = null
    }

    /**
     * He swiped to reply: a public mode (Everyone, Decide, Team task) gives way and true is
     * returned, so the reply takes the bar. An armed whisper stays (false): a private draft must
     * never fall back to the whole room.
     */
    fun yieldToReply(): Boolean {
        if (mode is RoomComposerMode.Whisper) return false
        mode = null
        return true
    }

    /** What [parts] are sent as with the armed mode applied ([RoomComposer.outgoing]); the mode is spent. */
    fun send(parts: List<UIMessagePart>): RoomOutgoing = RoomComposer.outgoing(mode, parts).also { mode = null }
}

/**
 * Above a crew chat's composer: the chips (Everyone · Decide · Whisper · Crew task; a talk-only
 * crew chat only Everyone · Whisper), then one line: the armed mode's bar, else the reply bar,
 * else (work mode) the To-line. In a talk-only crew chat a draft that asks for a crew task says
 * plainly that it will be answered as talk. In a 1:1 chat with a lead ([oneToOne]) only the
 * "Crew task" chip and its bar. Nothing without a crew ([roster] null).
 */
@Composable
fun RoomComposerHead(
    roster: RoomRoster?,
    config: RoomConfig,
    draft: String,
    armed: RoomComposerMode?,
    onArm: (RoomComposerMode) -> Unit,
    onDisarm: () -> Unit,
    modifier: Modifier = Modifier,
    reply: RoomReplyTarget? = null,
    onClearReply: () -> Unit = {},
    onPick: (RoomPeer?) -> Unit = {},
    /** A chat room: no Decide and no Team task chip, and no To-line (a group chat has no "who answers" line). */
    social: Boolean = false,
    /** The chat so far, for the To-line's audience. */
    messages: List<me.rerere.ai.ui.UIMessage> = emptyList(),
    /** He tapped "Everyone, just this once" ([me.rerere.rikkahub.room.RoomPresence.allowedOnce]). */
    allowedOnce: Boolean = false,
    /** A 1:1 chat with a lead (B7): the "Crew task" chip alone, no reply bar and no To-line. */
    oneToOne: Boolean = false,
) {
    if (roster == null) return
    val chips = if (oneToOne) listOf(RoomComposerChip.TEAM_TASK) else RoomComposer.chips(social)
    // Whispering is offered where the chip is.
    val whisper = RoomComposerChip.WHISPER in chips
    val whisperTo: (RoomPeer) -> Unit = { peer -> onArm(RoomComposerMode.Whisper(peer.id)) }
    Column(modifier = modifier.fillMaxWidth()) {
        RoomModeChips(roster = roster, chips = chips, armed = armed, onArm = onArm)
        when {
            armed != null -> RoomArmedBar(mode = armed, roster = roster, onClear = onDisarm)
            oneToOne -> Unit
            reply != null -> RoomReplyBar(target = reply, peer = roster.peer(reply.speakerId), onClear = onClearReply)
            !social -> RoomToLine(
                roster = roster,
                draft = draft,
                config = config,
                messages = messages,
                allowedOnce = allowedOnce,
                onPick = onPick,
                onWhisper = if (whisper) whisperTo else null,
            )
        }
        // Under the reply bar too: replying does not make "Crew task: …" start one.
        if (social && armed == null && RoomTaskFlow.goalOf(draft) != null) TalkOnlyNote()
    }
}

@Composable
private fun RoomModeChips(roster: RoomRoster, chips: List<RoomComposerChip>, armed: RoomComposerMode?, onArm: (RoomComposerMode) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        chips.forEach { chip ->
            when (chip) {
                RoomComposerChip.EVERYONE -> ModeChip(stringResource(R.string.room_to_everyone_item), armed == RoomComposerMode.Everyone) {
                    onArm(RoomComposerMode.Everyone)
                }
                RoomComposerChip.DECIDE -> ModeChip(stringResource(R.string.room_closing_decide), armed == RoomComposerMode.Decide) {
                    onArm(RoomComposerMode.Decide)
                }
                RoomComposerChip.WHISPER -> Box {
                    ModeChip(stringResource(R.string.room_chip_whisper), armed is RoomComposerMode.Whisper) { picking = true }
                    // Picking a member arms the whisper; dismissing arms nothing.
                    AppDropdownMenu(expanded = picking, onDismissRequest = { picking = false }) {
                        RoomWhisperChoices(roster) { peer ->
                            picking = false
                            onArm(RoomComposerMode.Whisper(peer.id))
                        }
                    }
                }
                RoomComposerChip.TEAM_TASK -> ModeChip(stringResource(R.string.room_team_title), armed == RoomComposerMode.TeamTask) {
                    onArm(RoomComposerMode.TeamTask)
                }
            }
        }
    }
}

/**
 * A talk-only crew chat never starts a crew task (B7): a draft that asks for one is answered as
 * talk, and this line says so before he sends it.
 */
@Composable
private fun TalkOnlyNote() {
    Text(
        text = stringResource(R.string.room_talk_only_no_task),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 12.dp, top = 4.dp),
    )
}

/** A quiet outlined chip; the armed one is tinted. */
@Composable
private fun ModeChip(label: String, armed: Boolean, onClick: () -> Unit) {
    val surfaces = MaterialTheme.appSurfaces
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (armed) surfaces.accentContainer else Color.Transparent,
        contentColor = if (armed) surfaces.onAccentContainer else MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, if (armed) MaterialTheme.colorScheme.primary else surfaces.hairline),
        modifier = Modifier.semantics { selected = armed },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            softWrap = false,
            // Four chips fit a 360dp phone without the last one cut at the edge.
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

/** The members to whisper to, each with its face: in the To-line's menu and under the Whisper chip. */
@Composable
fun ColumnScope.RoomWhisperChoices(roster: RoomRoster, onWhisper: (RoomPeer) -> Unit) {
    roster.members.forEach { peer ->
        AppMenuItem(
            text = { Text(stringResource(R.string.room_whisper_to, peer.name)) },
            leadingIcon = { AgentFace(peer = peer, size = 20.dp) },
            onClick = { onWhisper(peer) },
        )
    }
}

/** In the To-line's place while a mode is armed: a thin coloured bar with its plain name and a ×. */
@Composable
private fun RoomArmedBar(mode: RoomComposerMode, roster: RoomRoster, onClear: () -> Unit) {
    val whisperPeer = (mode as? RoomComposerMode.Whisper)?.let { roster.peer(it.member) }
    val label = when (mode) {
        RoomComposerMode.Everyone -> stringResource(R.string.room_to_everyone_item)
        RoomComposerMode.Decide -> stringResource(R.string.room_closing_decide)
        RoomComposerMode.TeamTask -> stringResource(R.string.room_team_title)
        is RoomComposerMode.Whisper ->
            whisperPeer?.let { stringResource(R.string.room_whisper_to, it.name) } ?: stringResource(R.string.room_chip_whisper)
    }
    val ink = whisperPeer?.ink?.ink ?: MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 8.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .width(2.dp)
                .height(16.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(ink),
        )
        if (mode is RoomComposerMode.Whisper) {
            Icon(HugeIcons.LockKeyhole, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = ink,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onClear, modifier = Modifier.size(32.dp)) {
            Icon(
                HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.room_mode_off, label),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
