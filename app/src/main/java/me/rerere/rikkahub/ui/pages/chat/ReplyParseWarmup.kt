package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.richtext.MARKDOWN_MAX_SYNC_CHARS
import me.rerere.rikkahub.ui.components.richtext.warmMarkdownParse

/** How many rows on each side of the screen (or of where a chat opens) are parsed ahead. */
internal const val WARM_REPLY_RADIUS = 4

/**
 * The texts of the finished replies in rows [first]..[last] and [radius] rows around them that
 * need getting ready, the rows on screen first, then outward: long ones and ones with math. A
 * reply longer than the sync limit is parsed off the main thread and used to come in empty, then
 * grow: opening a chat it pushed the end off the screen, and scrolling up it slid what he was
 * reading down under his finger. A formula is typeset off the main thread and drew as its source
 * first, so its row changed height too. These are got ready ahead so each shows in full on its
 * first frame. [displayText] gives a reply's text as drawn, or null to leave it out.
 */
internal fun repliesToWarm(
    groups: List<AutoCompactionMessageGroup>,
    first: Int,
    last: Int,
    radius: Int = WARM_REPLY_RADIUS,
    displayText: (message: UIMessage, text: String) -> String?,
): List<String> {
    if (groups.isEmpty()) return emptyList()
    val from = (minOf(first, last) - radius).coerceAtLeast(0)
    val to = (maxOf(first, last) + radius).coerceAtMost(groups.lastIndex)
    if (from > to) return emptyList()
    fun distance(row: Int) = when {
        row < minOf(first, last) -> minOf(first, last) - row
        row > maxOf(first, last) -> row - maxOf(first, last)
        else -> 0
    }
    val texts = ArrayList<String>()
    for (row in (from..to).sortedBy(::distance)) {
        val message = groups[row].displayMessage
        if (message.role != MessageRole.ASSISTANT) continue
        for (part in message.parts) {
            if (part !is UIMessagePart.Text || (part.text.length <= MARKDOWN_MAX_SYNC_CHARS && !mayHoldMath(part.text))) continue
            displayText(message, part.text)?.let { texts += it }
        }
    }
    return texts
}

/** A cheap look for math delimiters: `$`, `\(` or `\[`. */
internal fun mayHoldMath(text: String): Boolean = '$' in text || "\\(" in text || "\\[" in text

/**
 * Gathers the texts ([texts], e.g. [repliesToWarm]) and parses them into the shared parse cache,
 * both off the main thread (a long reply's text as drawn costs regex work too). Texts already
 * parsed are skipped.
 */
internal suspend fun warmReplyParses(texts: () -> List<String>) {
    withContext(Dispatchers.Default) {
        for (text in texts()) {
            ensureActive()
            // A reply that does not parse is left to its own parse when it is drawn.
            runCatching { warmMarkdownParse(text) }
                .onFailure { android.util.Log.w("ReplyParseWarmup", "a reply could not be parsed ahead", it) }
        }
    }
}

/**
 * Runs [warm] as its own job in [scope] and waits for it [capMs] at most. A parse cannot be
 * interrupted midway, so a timeout around the parse itself only returned once that parse was
 * done (a chat stayed out of sight for as long as its longest reply took). The job goes on after
 * the cap and still fills the caches. True when it finished in time.
 */
internal suspend fun warmWithin(scope: CoroutineScope, capMs: Long, warm: suspend () -> Unit): Boolean {
    val job = scope.launch { warm() }
    return withTimeoutOrNull(capMs) { job.join() } != null
}

/**
 * Puts a chat at its place as it opens: [warm] first (at most [capMs]), then the list is asked
 * to show [target] (row, offset), or the end ([bottomIndex]) when there is none.
 * requestScrollToItem, not scrollToItem: it does not wait for a layout, so the first layout
 * with the messages is already at the place.
 */
internal suspend fun placeChatOnOpen(
    listState: LazyListState,
    target: Pair<Int, Int>?,
    bottomIndex: Int,
    scope: CoroutineScope,
    capMs: Long,
    warm: (suspend () -> Unit)?,
) {
    if (warm != null) warmWithin(scope, capMs, warm)
    if (target != null) {
        listState.requestScrollToItem(target.first, target.second)
    } else {
        listState.requestScrollToItem(bottomIndex)
    }
}
