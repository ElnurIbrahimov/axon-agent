package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment

/** The buttons under a finished reply open over this long. */
internal const val REPLY_ACTIONS_ENTER_MS = 180

/** The stats join the button row this long after the buttons start to open. */
internal const val REPLY_STATS_DELAY_MS = 80

/**
 * A message is complete on screen once its stream has ended ([loading] false) and every text part
 * has revealed its last word. While the pacer still flushes the tail, it is not.
 */
internal fun replyRevealComplete(loading: Boolean, partsRevealed: Collection<Boolean>): Boolean =
    !loading && partsRevealed.all { it }

/** The stats fade in a beat after the buttons (used inside [ReplyActionRow]'s content). */
internal val ReplyStatsEnter: EnterTransition = fadeIn(tween(160, delayMillis = REPLY_STATS_DELAY_MS))
internal val ReplyStatsExit: ExitTransition = fadeOut(tween(120))

/**
 * The finished reply's button row: it opens downward in one beat ([REPLY_ACTIONS_ENTER_MS]) once
 * [visible], instead of its full height landing in one frame, and folds back up when hidden.
 */
@Composable
internal fun ColumnScope.ReplyActionRow(
    visible: Boolean,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(tween(REPLY_ACTIONS_ENTER_MS), expandFrom = Alignment.Top) +
            fadeIn(tween(REPLY_ACTIONS_ENTER_MS)),
        exit = shrinkVertically(tween(120), shrinkTowards = Alignment.Top) + fadeOut(tween(120)),
        label = "replyActions",
        content = content,
    )
}

/** The memory receipt arrives seconds after the reply: it opens under the buttons, not above them. */
@Composable
internal fun ColumnScope.NotedReceiptReveal(
    visible: Boolean,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(tween(220), expandFrom = Alignment.Top) + fadeIn(tween(220)),
        exit = shrinkVertically(tween(160), shrinkTowards = Alignment.Top) + fadeOut(tween(160)),
        label = "notedReceipt",
        content = content,
    )
}
