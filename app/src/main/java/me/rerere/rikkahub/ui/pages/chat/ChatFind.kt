package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Search01
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.stripMarkdown
import kotlin.uuid.Uuid

/** One match of "Search this chat": the message it is in and where in its shown text. */
internal data class FindHit(val nodeId: Uuid, val start: Int, val textLength: Int)

/** Every case-insensitive occurrence of [query] in the messages' shown text, in chat order. */
internal fun findHits(texts: List<Pair<Uuid, String>>, query: String): List<FindHit> {
    val needle = query.trim()
    if (needle.isEmpty()) return emptyList()
    val hits = mutableListOf<FindHit>()
    texts.forEach { (id, text) ->
        var index = text.indexOf(needle, ignoreCase = true)
        while (index >= 0) {
            hits += FindHit(id, index, text.length)
            index = text.indexOf(needle, index + needle.length, ignoreCase = true)
        }
    }
    return hits
}

/** The first search after typing waits this long, so a word is not searched letter by letter. */
internal const val FIND_DEBOUNCE_MS = 150L

/** While the chat keeps changing (a reply streaming), the matches refresh at most this often. */
internal const val FIND_REFRESH_MS = 500L

/** The shown text of every visible message, as the search reads it. */
internal fun findTexts(nodes: List<MessageNode>): List<Pair<Uuid, String>> =
    nodes.visibleInChat().map { node ->
        // A finished message's text is kept read; one still being written changes every refresh.
        node.id to node.currentMessage.toText().stripMarkdown(cacheHtml = node.currentMessage.finishedAt != null)
    }

/**
 * The matches for [query] as the chat's [nodes] change. The search used to restart on every
 * change, so while a reply streamed (a change every 50 ms) its 150 ms wait never ended and the
 * matches froze until the reply was done; it now searches, then refreshes at most every
 * [FIND_REFRESH_MS] with the latest chat.
 */
internal fun findHitsFlow(nodes: Flow<List<MessageNode>>, query: String): Flow<List<FindHit>> = flow {
    delay(FIND_DEBOUNCE_MS)
    nodes.conflate().collect { list ->
        emit(findHits(findTexts(list), query))
        delay(FIND_REFRESH_MS)
    }
}

/** The match the arrows move to; wraps at both ends. */
internal fun stepFind(current: Int, count: Int, forward: Boolean): Int =
    if (count == 0) 0 else ((current + if (forward) 1 else -1) % count + count) % count

/** The bar under the chat header: the search words, "3 of 12", up/down, the outline list and close. */
@Composable
internal fun ChatFindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    current: Int,
    count: Int,
    outline: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleOutline: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(
        modifier = modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .weight(1f)
                .focusRequester(focus),
            placeholder = { Text(stringResource(R.string.chat_find_placeholder)) },
            leadingIcon = { Icon(HugeIcons.Search01, contentDescription = null, modifier = Modifier.size(20.dp)) },
            singleLine = true,
            shape = CircleShape,
        )
        if (query.isNotBlank()) {
            Text(
                text = if (count == 0) {
                    stringResource(R.string.chat_find_none)
                } else {
                    stringResource(R.string.chat_find_count, current + 1, count)
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        IconButton(onClick = onPrevious, enabled = count > 0) {
            Icon(HugeIcons.ArrowUp01, stringResource(R.string.chat_find_previous))
        }
        IconButton(onClick = onNext, enabled = count > 0) {
            Icon(HugeIcons.ArrowDown01, stringResource(R.string.chat_find_next))
        }
        IconButton(onClick = onToggleOutline) {
            Icon(
                HugeIcons.LeftToRightListBullet,
                stringResource(R.string.chat_outline),
                tint = if (outline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onClose) {
            Icon(HugeIcons.Cancel01, stringResource(R.string.chat_find_close))
        }
    }
}
