package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import kotlin.uuid.Uuid

/** U6 - where the replies that came while the chat was away start, and how many came. */
data class UnreadMark(val nodeId: Uuid, val count: Int)

/**
 * The first reply that finished after the chat was last read ([sinceMs]), among the messages the
 * chat shows, and how many replies came from there on. Null when nothing came since.
 */
internal fun unreadMark(
    nodes: List<MessageNode>,
    sinceMs: Long?,
    zone: TimeZone = TimeZone.currentSystemDefault(),
): UnreadMark? {
    sinceMs ?: return null
    val visible = nodes.visibleInChat()
    fun isReply(node: MessageNode) = node.currentMessage.role == MessageRole.ASSISTANT
    val first = visible.indexOfFirst { node ->
        val message = node.currentMessage
        isReply(node) && (message.finishedAt ?: message.createdAt).toInstant(zone).toEpochMilliseconds() > sinceMs
    }
    if (first < 0) return null
    return UnreadMark(visible[first].id, visible.drop(first).count(::isReply))
}

/** The line above the first new reply: "3 new". */
@Composable
internal fun NewRepliesDivider(count: Int, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), color = ink.copy(alpha = 0.35f))
        Text(
            text = pluralStringResource(R.plurals.chat_new_replies, count, count),
            style = MaterialTheme.typography.labelSmall,
            color = ink,
            modifier = Modifier.padding(horizontal = 10.dp),
        )
        HorizontalDivider(modifier = Modifier.weight(1f), color = ink.copy(alpha = 0.35f))
    }
}
