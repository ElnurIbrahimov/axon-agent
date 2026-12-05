package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.ui.components.room.AssistantFace

/**
 * audit/rooms P4 - the room strip under the chat header.
 *
 * One 36dp row, only for room conversations: who is in the room (the last round's speakers in
 * full) and how it decides who speaks. Everything is one tap target that opens [RoomSettingsSheet] - the
 * header itself is already the densest surface in the app (title, model, quota, context meter),
 * so the room does not get a second row of chips up there.
 *
 * Deliberately no stop button: the composer already owns the stop affordance while a round is
 * running, and a second one in the strip would be a decorative duplicate (two stop buttons for
 * one generation is how users learn to distrust both).
 */
@Composable
fun RoomBar(
    mode: RoomMode,
    members: List<Assistant>,
    lastRoundSpeakers: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Live work on the board. Empty means the strip says nothing: a room
     * that only talks should not carry a permanent "0 open".
     */
    board: RoomBoardCounts = RoomBoardCounts.EMPTY,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = CircleShape,
        modifier = modifier.padding(horizontal = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .clickable(onClick = onClick)
                .padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RoomAvatarStack(members = members, speakingIds = lastRoundSpeakers)
            Text(
                text = modeLabel(mode),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // No round counts and no cost here: a premium room hides its meters (cost is in the
            // Budget tab).
            if (!board.isEmpty) {
                // The board is the difference between "the room talked" and "the room is working":
                // it is the only line here that can mean something is still in flight.
                Text(
                    text = stringResource(
                        R.string.room_board_summary,
                        board.open,
                        board.working,
                    ) + if (board.blocked > 0) {
                        " \u00b7 " + stringResource(R.string.room_board_status_blocked) +
                            ": " + board.blocked
                    } else {
                        ""
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Overlapping member avatars, capped at four with a "+N" tail.
 *
 * Roster order is drawn as-is: the host is leftmost, because it is the member that answers by
 * default and the eye lands on the first circle. `speakingIds` dims everyone who did not take
 * part in the last round, so the stack answers "who actually spoke" without a second row of
 * text.
 */
@Composable
fun RoomAvatarStack(
    members: List<Assistant>,
    speakingIds: List<String>,
    modifier: Modifier = Modifier,
) {
    val visible = members.take(MAX_STACK)
    val overflow = members.size - visible.size
    // Overlap by offset, not by negative padding: Compose rejects a negative PaddingElement
    // outright ("Padding must be non-negative"), which crashed the strip the moment a room
    // existed. The container is sized explicitly so the overlap does not leave a phantom gap.
    val avatarSize = 22.dp
    val step = 14.dp
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier.size(
                width = avatarSize + step * (visible.size - 1).coerceAtLeast(0),
                height = avatarSize,
            )
        ) {
            visible.forEachIndexed { index, member ->
                val dimmed = speakingIds.isNotEmpty() && member.id.toString() !in speakingIds
                Box(
                    modifier = Modifier
                        .offset(x = step * index)
                        .size(avatarSize)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(1.dp),
                ) {
                    AssistantFace(
                        assistant = member,
                        ink = null,
                        size = avatarSize - 2.dp,
                        // A member that did not take part in the last round is faded, so the
                        // stack answers "who actually spoke" without a second row.
                        modifier = if (dimmed) Modifier.alpha(0.45f) else Modifier,
                    )
                }
            }
        }
        if (overflow > 0) {
            Text(
                text = "+$overflow",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** Human label for a room's routing mode, shared by the strip, the chip and the sheet. */
@Composable
fun modeLabel(mode: RoomMode): String = when (mode) {
    RoomMode.MENTION -> stringResource(R.string.room_mode_mention)
    RoomMode.HOST_INVITES -> stringResource(R.string.room_mode_host_invites)
    RoomMode.OPEN_FLOOR -> stringResource(R.string.room_mode_open_floor)
    RoomMode.PANEL -> stringResource(R.string.room_mode_panel)
    RoomMode.NONE -> stringResource(R.string.room_mode_mention)
}

/** Cost hint shown under a mode option: the honest per-message price of each mode. */
@Composable
fun modeCostLabel(mode: RoomMode): String = when (mode) {
    RoomMode.MENTION -> stringResource(R.string.room_mode_mention_cost)
    RoomMode.HOST_INVITES -> stringResource(R.string.room_mode_host_invites_cost)
    RoomMode.OPEN_FLOOR -> stringResource(R.string.room_mode_open_floor_cost)
    RoomMode.PANEL -> stringResource(R.string.room_mode_panel_cost)
    RoomMode.NONE -> stringResource(R.string.room_mode_mention_cost)
}

private const val MAX_STACK = 4
