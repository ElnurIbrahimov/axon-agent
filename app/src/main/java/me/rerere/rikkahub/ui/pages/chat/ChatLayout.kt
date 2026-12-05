package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * One outer width policy for the chat surface.
 *
 * `fillMaxWidth()` tightens the incoming constraints, so a later `widthIn(max = …)` can never
 * shrink the result. Width must therefore be bounded BEFORE filling.
 *
 * This caps the outer columns only; the transcript's 16dp content padding and the composer's
 * 10dp margins are intentionally retained, so inner text edges are not forced to match.
 */
internal val ChatColumnMaxWidth = 840.dp

internal fun Modifier.chatColumnWidth(): Modifier =
    widthIn(max = ChatColumnMaxWidth).fillMaxWidth()
