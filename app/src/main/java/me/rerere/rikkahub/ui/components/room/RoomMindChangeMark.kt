package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.R
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import kotlin.uuid.Uuid

/** Rooms (C2): every changed mind on screen, by the reply that carries its line ([RoomMindChange.marks]). */
val LocalRoomMindChanges = staticCompositionLocalOf<Map<Uuid, RoomMindChange.Mark>> { emptyMap() }

/** On a reply that carries a changed mind: its quiet line, and the sheet a tap opens. */
@Composable
fun RoomMindChangeMark(messageId: Uuid, modifier: Modifier = Modifier) {
    val mark = LocalRoomMindChanges.current[messageId] ?: return
    val roster = LocalRoomRoster.current ?: return
    val peer = roster.peer(mark.member) ?: return
    var open by rememberSaveable(messageId) { mutableStateOf(false) }
    RoomMindChangeLine(peer = peer, was = mark.was, onClick = { open = true }, modifier = modifier)
    if (open) RoomMindChangeSheet(mark = mark, peer = peer, roster = roster, onDismiss = { open = false })
}

/** "Vera changed their mind · was: wait for Q2 data", on one line; tap for what moved it. */
@Composable
fun RoomMindChangeLine(peer: RoomPeer, was: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val text = if (was.isNullOrBlank()) {
        stringResource(R.string.room_changed_mind_plain, peer.name)
    } else {
        stringResource(R.string.room_changed_mind, peer.name, was)
    }
    Text(
        text = buildAnnotatedString {
            append(text)
            val at = text.indexOf(peer.name)
            if (peer.name.isNotBlank() && at >= 0) {
                addStyle(SpanStyle(color = peer.ink.ink, fontWeight = FontWeight.SemiBold), at, at + peer.name.length)
            }
        },
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(top = 6.dp, bottom = 2.dp),
    )
}

/**
 * The first answer, and what moved it: the colleague's sentence by its face and name, and "New
 * fact" or "Went with the majority". The one call is made the first time it opens; once it found
 * something that is kept on the reply and read from there.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomMindChangeSheet(mark: RoomMindChange.Mark, peer: RoomPeer, roster: RoomRoster, onDismiss: () -> Unit) {
    val lookup = LocalRoomMessageLookup.current
    val explain = LocalRoomActions.current?.explainChange
    val first = remember(mark) { mark.firstId?.let(lookup)?.toText()?.takeIf { it.isNotBlank() } ?: mark.was.orEmpty() }
    var found by remember(mark.messageId) { mutableStateOf(lookup(mark.messageId)?.let(RoomMindChange::explanationOf)) }
    var reading by remember(mark.messageId) { mutableStateOf(found == null && explain != null) }
    LaunchedEffect(mark.messageId) {
        if (found != null || explain == null) return@LaunchedEffect
        found = try {
            explain(mark.messageId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Exception) {
            null
        }
        reading = false
    }
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = stringResource(R.string.room_changed_mind_plain, peer.name), style = MaterialTheme.typography.titleMedium)
            RoomMindChangeDetails(first = first, explanation = found, reading = reading, roster = roster)
        }
    }
}

/** The sheet's body: still reading, what moved it, or that it could not tell. */
@Composable
fun RoomMindChangeDetails(
    first: String,
    explanation: RoomMindChange.Explanation?,
    reading: Boolean,
    roster: RoomRoster,
    modifier: Modifier = Modifier,
) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.room_change_first_answer), style = MaterialTheme.typography.labelMedium, color = quiet)
            Text(first, style = MaterialTheme.typography.bodyMedium, maxLines = FIRST_LINES, overflow = TextOverflow.Ellipsis)
        }
        when {
            reading -> Text(stringResource(R.string.room_change_reading), style = MaterialTheme.typography.bodyMedium, color = quiet)
            explanation == null -> Text(stringResource(R.string.room_change_unknown), style = MaterialTheme.typography.bodyMedium, color = quiet)
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.room_change_moved_by), style = MaterialTheme.typography.labelMedium, color = quiet)
                explanation.quote?.let { quote ->
                    val by = explanation.by?.let(roster::peer)
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (by != null) AgentFace(peer = by, size = 24.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (by != null) {
                                Text(by.name, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = by.ink.ink)
                            }
                            Text("“$quote”", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                val label = when (explanation.label) {
                    RoomMindChange.NEW_FACT -> stringResource(R.string.room_change_new_fact)
                    RoomMindChange.MAJORITY -> stringResource(R.string.room_change_majority)
                    else -> null
                }
                if (label != null) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/** The first answer shows at most this many lines in the sheet. */
private const val FIRST_LINES = 8
