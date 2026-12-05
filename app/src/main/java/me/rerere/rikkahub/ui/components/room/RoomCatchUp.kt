package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.RoomCatchUpCard
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * C4 - catch me up: the card at the top of a room he comes back to. "Since you left · 2 rounds ·
 * Rex and Vera picked Bolt · 1 question waits for you", after the faces of who spoke (four, then
 * "+2"). A tap opens the first new message.
 */
@Composable
fun CatchUpCard(card: RoomCatchUpCard, roster: RoomRoster, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val words = RoomCatchUpCard.Words(
        since = stringResource(R.string.room_catch_up_since),
        rounds = pluralStringResource(R.plurals.room_catch_up_rounds, card.rounds, card.rounds),
        waiting = if (card.waiting > 0) pluralStringResource(R.plurals.room_catch_up_waiting, card.waiting, card.waiting) else null,
        picked = stringResource(R.string.room_catch_up_picked),
        agreed = stringResource(R.string.room_catch_up_agreed),
        agree = stringResource(R.string.room_closing_agree),
        dissents = stringResource(R.string.room_round_dissents),
        and = stringResource(R.string.room_names_and),
        separator = stringResource(R.string.room_list_separator),
    )
    val line = card.text(words, nameOf = { id -> roster.peer(id)?.name })
    val faces = card.faces.mapNotNull(roster::peer)
    val shape = MaterialTheme.shapes.large
    AppCard(
        onClick = onOpen,
        shape = shape,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        // In dark mode the soft shadow is only a hairline: a ring keeps the card apart from the list.
        modifier = modifier.border(1.dp, MaterialTheme.appSurfaces.cardBorder, shape),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (faces.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    faces.forEach { peer -> AgentFace(peer = peer, size = CATCH_UP_FACE, ringed = false) }
                    if (card.moreFaces > 0) {
                        Text(
                            text = "+${card.moreFaces}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = buildAnnotatedString {
                    // "Since you left" leads in a firmer weight; the rest reads as one quiet line.
                    if (line.startsWith(words.since)) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Medium)) { append(words.since) }
                        append(line.removePrefix(words.since))
                    } else {
                        append(line)
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Where the card sits: one gentle entrance when there is one, a short fade when it goes; with
 * reduced motion it simply appears and goes. Nothing loops.
 */
@Composable
fun CatchUpCardSlot(card: RoomCatchUpCard?, roster: RoomRoster?, onOpen: (RoomCatchUpCard) -> Unit, modifier: Modifier = Modifier) {
    val still = rememberReducedMotion()
    // The card it last showed, so it can fade out after its model is gone.
    val last = remember { arrayOfNulls<RoomCatchUpCard>(1) }
    if (card != null) last[0] = card
    AnimatedVisibility(
        visible = card != null && roster != null,
        enter = if (still) EnterTransition.None else fadeIn(tween(CATCH_UP_ENTER_MS)) + slideInVertically(tween(CATCH_UP_ENTER_MS)) { -it / 4 },
        exit = if (still) ExitTransition.None else fadeOut(tween(CATCH_UP_EXIT_MS)),
        modifier = modifier,
    ) {
        val shown = last[0]
        if (shown != null && roster != null) CatchUpCard(card = shown, roster = roster, onOpen = { onOpen(shown) })
    }
}

private val CATCH_UP_FACE = 20.dp
private const val CATCH_UP_ENTER_MS = 260
private const val CATCH_UP_EXIT_MS = 140
