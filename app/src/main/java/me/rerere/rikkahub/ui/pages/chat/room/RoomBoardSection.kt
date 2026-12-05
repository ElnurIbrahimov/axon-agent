package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

/**
 * What the room is working on, as a person reads it.
 *
 * The board was invisible machinery until this existed: members could add, claim and close work and
 * the only evidence was a tool card scrolling past. The strip and this section are how a user sees
 * that a room is doing something rather than talking about doing it.
 *
 * Read-only apart from DROP. Ownership and status are decided by the members (they are the ones
 * with the claim rules); a user overriding a claim would be a second, contradictory source of
 * truth. Dropping work nobody will do is the one thing only the user can decide.
 */
@Composable
fun RoomBoardSection(
    tasks: List<RoomTaskEntity>,
    memberNames: Map<String, String>,
    onDrop: (String) -> Unit,
    modifier: Modifier = Modifier,
    claims: List<RoomClaimEntity> = emptyList(),
    onWithdrawClaim: (String) -> Unit = {},
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.room_board_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (tasks.isEmpty()) {
            Text(
                text = stringResource(R.string.room_board_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Live work first, finished work faded out last: the board is a to-do list, not a log.
        tasks.take(MAX_ROWS).forEach { task ->
            RoomBoardRow(
                task = task,
                ownerName = task.ownerMember?.let { memberNames[it] ?: it },
                canDrop = task.status == RoomTaskEntity.Status.OPEN.wire ||
                    task.status == RoomTaskEntity.Status.BLOCKED.wire,
                onDrop = { onDrop(task.id) },
            )
        }
        if (tasks.size > MAX_ROWS) {
            Text(
                text = stringResource(R.string.room_board_more, tasks.size - MAX_ROWS),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        RoomClaimsList(claims = claims, memberNames = memberNames, onWithdraw = onWithdrawClaim)
    }
}

/** C3 - the claims list under the board: decisions first, then disputes. Withdrawn rows are hidden. */
@Composable
private fun RoomClaimsList(
    claims: List<RoomClaimEntity>,
    memberNames: Map<String, String>,
    onWithdraw: (String) -> Unit,
) {
    val order = listOf(
        RoomClaimEntity.Status.DECIDED.wire,
        RoomClaimEntity.Status.DISPUTED.wire,
        RoomClaimEntity.Status.BACKED.wire,
        RoomClaimEntity.Status.STATED.wire,
    )
    val live = claims.filter { it.status in order }
        .sortedWith(compareBy<RoomClaimEntity> { order.indexOf(it.status) }.thenByDescending { it.updatedAtMs })
    if (live.isEmpty()) return
    Text(
        text = stringResource(R.string.room_claims_title),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(top = 8.dp),
    )
    live.take(MAX_ROWS).forEach { claim ->
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                color = when (claim.status) {
                    RoomClaimEntity.Status.DECIDED.wire -> MaterialTheme.colorScheme.secondaryContainer
                    RoomClaimEntity.Status.DISPUTED.wire -> MaterialTheme.colorScheme.tertiaryContainer
                    else -> MaterialTheme.colorScheme.surfaceContainerLow
                },
                shape = CircleShape,
            ) {
                Text(
                    text = stringResource(
                        when (claim.status) {
                            RoomClaimEntity.Status.DECIDED.wire -> R.string.room_claim_status_decided
                            RoomClaimEntity.Status.DISPUTED.wire -> R.string.room_claim_status_disputed
                            RoomClaimEntity.Status.BACKED.wire -> R.string.room_claim_status_backed
                            else -> R.string.room_claim_status_stated
                        },
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = claim.text,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                val author = claim.author?.let { memberNames[it] }
                val dispute = claim.dispute?.takeIf { claim.status == RoomClaimEntity.Status.DISPUTED.wire }?.let { reason ->
                    stringResource(R.string.room_claim_disputed_by, claim.disputedBy?.let { memberNames[it] } ?: "?", reason)
                }
                val line = listOfNotNull(author, claim.source, dispute).joinToString(" \u00b7 ")
                if (line.isNotEmpty()) {
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.room_claim_withdraw),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clickable { onWithdraw(claim.id) }
                    .padding(4.dp)
                    .size(16.dp),
            )
        }
    }
}

@Composable
private fun RoomBoardRow(
    task: RoomTaskEntity,
    ownerName: String?,
    canDrop: Boolean,
    onDrop: () -> Unit,
) {
    val done = task.status == RoomTaskEntity.Status.DONE.wire ||
        task.status == RoomTaskEntity.Status.DROPPED.wire
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            color = statusColor(task.status),
            shape = CircleShape,
        ) {
            Text(
                text = stringResource(statusLabel(task.status)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = task.title,
                style = MaterialTheme.typography.bodyMedium,
                textDecoration = if (done) TextDecoration.LineThrough else null,
                color = if (done) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            // The owner is the answer to "who is doing this"; a note is the answer to "why is it
            // stuck". Both are one line, and neither is shown when there is nothing to show.
            val note = when (task.status) {
                RoomTaskEntity.Status.BLOCKED.wire -> task.blockedOn
                RoomTaskEntity.Status.DONE.wire -> task.result
                else -> null
            }?.trim()?.takeIf { it.isNotEmpty() }
            if (ownerName != null || note != null) {
                Text(
                    text = listOfNotNull(ownerName, note).joinToString(" \u00b7 "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (canDrop) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.room_board_drop),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .clickable(onClick = onDrop)
                    .padding(4.dp)
                    .size(16.dp),
            )
        }
    }
}

@Composable
private fun statusLabel(status: String): Int = when (status) {
    RoomTaskEntity.Status.CLAIMED.wire -> R.string.room_board_status_working
    RoomTaskEntity.Status.BLOCKED.wire -> R.string.room_board_status_blocked
    RoomTaskEntity.Status.DONE.wire -> R.string.room_board_status_done
    RoomTaskEntity.Status.DROPPED.wire -> R.string.room_board_status_dropped
    else -> R.string.room_board_status_open
}

@Composable
private fun statusColor(status: String) = when (status) {
    RoomTaskEntity.Status.CLAIMED.wire -> MaterialTheme.colorScheme.secondaryContainer
    RoomTaskEntity.Status.BLOCKED.wire -> MaterialTheme.colorScheme.tertiaryContainer
    RoomTaskEntity.Status.DONE.wire -> MaterialTheme.colorScheme.surfaceContainerHighest
    else -> MaterialTheme.colorScheme.surfaceContainerLow
}

/** Counts for the strip, derived from the board rather than stored beside it. */
data class RoomBoardCounts(val open: Int, val working: Int, val blocked: Int) {
    val isEmpty: Boolean get() = open == 0 && working == 0 && blocked == 0

    companion object {
        val EMPTY = RoomBoardCounts(0, 0, 0)

        fun of(tasks: List<RoomTaskEntity>): RoomBoardCounts = RoomBoardCounts(
            open = tasks.count { it.status == RoomTaskEntity.Status.OPEN.wire },
            working = tasks.count { it.status == RoomTaskEntity.Status.CLAIMED.wire },
            blocked = tasks.count { it.status == RoomTaskEntity.Status.BLOCKED.wire },
        )
    }
}

/** Hard cap: the sheet is scrolled by hand, and a 40-row board would bury the mode options. */
private const val MAX_ROWS = 8
