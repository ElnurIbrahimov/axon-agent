package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R

/**
 * Who wrote a room message, at the top of its run: the member's name in its colour, level with
 * its face in the gutter (see [RoomRunRow]). A reply to a colleague's hand-off says whom it
 * answers; a lone dissent says "dissents", in the accent. In a room this always shows, whatever
 * the avatar/model-name display settings say: "who said this" is the one thing a group chat must
 * never hide. The model is long-press info.
 */
@Composable
fun RoomMessageHeader(
    speaker: RoomPeer,
    answering: RoomPeer?,
    modifier: Modifier = Modifier,
    dissents: Boolean = false,
) {
    Row(
        modifier = modifier
            .heightIn(min = ROOM_FACE)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = me.rerere.rikkahub.room.RoomText.memberName(speaker.name, stringResource(R.string.assistant_page_default_assistant)),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = speaker.ink.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (dissents) {
            Text(
                text = stringResource(R.string.room_dissents),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
            )
        }
        if (answering != null) {
            Text(
                text = stringResource(R.string.room_answering, answering.name),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
    }
}
