package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.SourceSerif

/**
 * An empty room: who is in it, each with their face, name and what they are good at (their role,
 * one line; nothing when they have none). The room's own name and faces are in the top bar, so
 * they are not repeated here. With [showStarters], a tap on someone fills "@Rex " in the composer;
 * nothing is sent until the owner sends it.
 */
@Composable
fun RoomHero(
    roster: RoomRoster,
    showStarters: Boolean,
    onStarter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(0.38f))
        Column(
            modifier = Modifier.widthIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            roster.members.forEach { peer ->
                PersonRow(peer = peer, onAsk = if (showStarters) ({ onStarter("@" + peer.name + " ") }) else null)
            }
        }
        Spacer(Modifier.weight(0.62f))
    }
}

/** One member: face, name in its colour, and its role line under it. */
@Composable
private fun PersonRow(peer: RoomPeer, onAsk: (() -> Unit)?) {
    val askLabel = stringResource(R.string.room_hero_ask, peer.name)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .then(if (onAsk != null) Modifier.clickable(onClickLabel = askLabel, onClick = onAsk) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        AgentFace(peer = peer, size = HERO_FACE)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = peer.name,
                style = MaterialTheme.typography.titleMedium.copy(fontFamily = SourceSerif),
                fontWeight = FontWeight.SemiBold,
                color = peer.ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (peer.role.isNotBlank()) {
                Text(
                    text = peer.role,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val HERO_FACE = 40.dp
