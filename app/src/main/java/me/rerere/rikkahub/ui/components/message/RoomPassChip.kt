package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AlertCircle
import me.rerere.hugeicons.stroke.MinusSignCircle
import me.rerere.rikkahub.R

/**
 * audit/rooms P4 - "Writer passed".
 *
 * A silent wake is a real outcome, so it gets a visible, quiet marker instead of an empty bubble
 * or nothing at all: the user can see that an agent looked and chose not to speak. Deliberately
 * muted - a pass is not an achievement, and it must not compete with the answers around it.
 *
 * Collapsed by design: one line, no body. The marker carries no text (see [me.rerere.rikkahub.room.RoomPass]),
 * so there is nothing to expand. The [failed] variant reuses the shape for a call that errored.
 */
@Composable
fun RoomPassChip(
    name: String,
    modifier: Modifier = Modifier,
    /**
     * A wake whose model call failed. Same quiet shape as a pass, because
     * both are "nothing to read here", but a different icon and word: "passed" would be a lie
     * about a 500, and the error toast above is gone by the next reload.
     */
    failed: Boolean = false,
) {
    val label = if (failed) {
        R.string.room_fail_chip
    } else {
        R.string.room_pass_chip
    }
    val icon = if (failed) HugeIcons.AlertCircle else HugeIcons.MinusSignCircle
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
            Text(
                text = stringResource(
                    label,
                    name.ifBlank { stringResource(R.string.room_pass_unknown_member) },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
