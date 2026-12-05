package me.rerere.rikkahub.ui.components.room

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.RoomClosingChip
import me.rerere.rikkahub.room.RoomRoundLine
import me.rerere.rikkahub.room.RoomRoundSummary
import me.rerere.rikkahub.ui.components.message.formatCost
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid

/**
 * When a round settles, one quiet line under it: the faces it names and "Settled · Rex and Axon
 * agree · 38s", the round's line when two or more agree ([roundLine]: "3 agree · 3 makers ·
 * 4 sources", amber for one source between them, or "2 agree · Vera dissents"), then up to three
 * chips (Sum up, Decide, Hear X out). A long-press (or a tap) on the line shows each member's time
 * and cost: "Rex · 14s · $0.004". No counts and no cost on the line itself.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoomClosingLine(
    summary: RoomRoundSummary,
    roster: RoomRoster,
    chips: List<RoomClosingChip>,
    onChip: (RoomClosingChip) -> Unit,
    modifier: Modifier = Modifier,
    roundLine: RoomRoundLine? = null,
) {
    val words = RoomRoundSummary.Words(
        settled = stringResource(R.string.room_closing_settled),
        agree = stringResource(R.string.room_closing_agree),
        answered = stringResource(R.string.room_closing_answered),
        and = stringResource(R.string.room_names_and),
        separator = stringResource(R.string.room_list_separator),
    )
    val line = summary.text(words, nameOf = { id -> roster.peer(id)?.name }, duration = elapsedText(summary.seconds))
    val named = summary.agreeing.takeIf { it.size >= 2 } ?: summary.answered
    val faces = named.mapNotNull(roster::peer).take(CLOSING_FACES)
    val receipts = summary.receipts.mapNotNull { receipt -> receipt.member.toUuidOrNull()?.let(roster::peer)?.let { it to receipt } }
    var open by rememberSaveable(summary.anchorId.toString()) { mutableStateOf(false) }
    val receiptLabel = stringResource(R.string.room_closing_receipt)
    Column(
        modifier = modifier.padding(start = ROOM_GUTTER),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .clip(MaterialTheme.shapes.small)
                .then(
                    if (receipts.isEmpty()) {
                        Modifier
                    } else {
                        Modifier.combinedClickable(
                            onClickLabel = receiptLabel,
                            onLongClickLabel = receiptLabel,
                            onClick = { open = !open },
                            onLongClick = { open = !open },
                        )
                    }
                )
                .padding(vertical = 2.dp),
        ) {
            if (faces.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    faces.forEach { peer -> AgentFace(peer = peer, size = CLOSING_FACE, ringed = false) }
                }
            }
            Text(
                text = line,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (roundLine != null) RoomRoundLineText(roundLine, roster)
        val dissenter = summary.dissenter?.let(roster::peer)?.name.orEmpty()
        if (chips.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                chips.forEach { chip ->
                    ReactionChip(onClick = { onChip(chip) }) {
                        Text(
                            text = when (chip) {
                                RoomClosingChip.SUM_UP -> stringResource(R.string.room_standing_sum_up)
                                RoomClosingChip.DECIDE -> stringResource(R.string.room_closing_decide)
                                RoomClosingChip.HEAR_OUT -> stringResource(R.string.room_hear_out, dissenter)
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        AnimatedVisibility(visible = open && receipts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                receipts.forEach { (peer, receipt) ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AgentFace(peer = peer, size = CLOSING_FACE, ringed = false)
                        Text(
                            text = listOfNotNull(
                                peer.name,
                                elapsedText(RoomRoundSummary.secondsOf(receipt.ms)),
                                receipt.costUsd?.let(::formatCost),
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/** "3 agree · 3 makers · 4 sources"; amber (the theme's warning) when one source is behind all of them. */
@Composable
private fun RoomRoundLineText(line: RoomRoundLine, roster: RoomRoster) {
    val agree = pluralStringResource(R.plurals.room_round_agree, line.agree, line.agree)
    val makers = pluralStringResource(R.plurals.room_round_makers, line.makers, line.makers)
    val sources = pluralStringResource(R.plurals.room_round_sources, line.sources, line.sources)
    val oneSource = stringResource(R.string.room_round_one_source)
    val dissent = line.dissenter?.let(roster::peer)?.name
    val dissents = dissent?.let { stringResource(R.string.room_round_dissents, it) }.orEmpty()
    val words = RoomRoundLine.Words(
        agree = { agree },
        makers = { makers },
        sources = { sources },
        oneSource = oneSource,
        dissents = { dissents },
    )
    Text(
        text = line.text(words, nameOf = { id -> roster.peer(id)?.name }),
        style = MaterialTheme.typography.labelMedium,
        color = if (line.oneSource) MaterialTheme.appSurfaces.warning else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private const val CLOSING_FACES = 3
private val CLOSING_FACE = 16.dp

private fun String.toUuidOrNull(): Uuid? = try {
    Uuid.parse(this)
} catch (notAnId: IllegalArgumentException) {
    null
}
