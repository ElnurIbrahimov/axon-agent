package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import kotlin.uuid.Uuid

/**
 * C3 - an aside's line in its room: "Aside · Rex, Vera: <result> · open", one quiet centred line,
 * not a bubble. A tap opens the aside ([onOpen]; null leaves the line without "open").
 */
@Composable
fun RoomAsideLine(together: String, result: String, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    val said = if (together.isBlank()) {
        stringResource(R.string.room_aside_title, result)
    } else {
        stringResource(R.string.room_aside_line, together, result)
    }
    val open = stringResource(R.string.room_aside_open)
    val link = MaterialTheme.colorScheme.primary
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = buildAnnotatedString {
                append(said)
                if (onOpen != null) {
                    append(" · ")
                    withStyle(SpanStyle(color = link)) { append(open) }
                }
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .clip(MaterialTheme.shapes.small)
                .then(if (onOpen != null) Modifier.clickable(onClickLabel = open, onClick = onOpen) else Modifier)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** An aside of one before anything is said: "Ask Rex about this", one quiet centred line. */
@Composable
fun RoomAsideEmpty(together: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(R.string.room_aside_empty, together),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}

/** The aside's own title: "Aside · Rex, Vera", and the room it came from under it; a tap opens the chat's options. */
@Composable
fun RoomAsideTitle(together: String, from: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        Text(
            text = stringResource(R.string.room_aside_title, together),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!from.isNullOrBlank()) {
            Text(
                text = stringResource(R.string.room_aside_from, from),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * "Take this aside with…": the room's members, faces and names; one or two may be picked, the
 * reply's speaker already is ([speaker]). Start hands the picked members on, the speaker first.
 */
@Composable
fun RoomAsidePicker(roster: RoomRoster, speaker: Uuid, onStart: (List<Uuid>) -> Unit, onDismiss: () -> Unit) {
    var picked by remember(speaker) { mutableStateOf(listOfNotNull(roster.peer(speaker)?.id)) }
    AppConfirmDialog(
        show = true,
        title = stringResource(R.string.room_aside_pick_title),
        confirmText = stringResource(R.string.room_aside_start),
        dismissText = stringResource(R.string.cancel),
        onConfirm = { if (picked.isEmpty()) onDismiss() else onStart(picked) },
        onDismiss = onDismiss,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.room_aside_pick_hint),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(bottom = 6.dp),
            )
            roster.members.forEach { peer ->
                val on = peer.id in picked
                // Two are picked: the others wait until one is taken off.
                val full = !on && picked.size >= RoomAside.MAX_MEMBERS
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(MaterialTheme.shapes.small)
                        .toggleable(value = on, enabled = !full, role = Role.Checkbox) {
                            picked = RoomAside.toggle(picked, peer.id)
                        }
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AgentFace(peer = peer, size = 32.dp, ringed = false)
                    Text(
                        text = peer.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (full) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (on) {
                        Icon(HugeIcons.Tick02, contentDescription = null, tint = peer.ink.ink, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}
