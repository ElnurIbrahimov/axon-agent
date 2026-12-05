package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The reading rhythm of a reply: one gap between blocks, more above headings, tight list items. */
object ReadingSpacing {
    /** Below every block (paragraph, list, quote, code, table) that has another block after it. */
    val block = 14.dp

    /** Extra space above a heading on top of [block]: 28 / 22 / 18 in total for h1-2 / h3 / h4+. */
    fun headingExtraTop(level: Int): Dp = when (level) {
        1, 2 -> 14.dp
        3 -> 8.dp
        else -> 4.dp
    }

    val headingBottom = 8.dp

    /** Between the items of one list. */
    val listItem = 6.dp

    /** The marker column (bullet or number); nested lists indent by it so wrapped lines hang. */
    val listMarker = 22.dp
}

/** The gaps between turns: a reply sits close under its question, the next question further away. */
object TurnSpacing {
    val userToReply = 12.dp
    val toNextTurn = 28.dp
    val default = 16.dp
}
