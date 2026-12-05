package me.rerere.rikkahub.ui.components.room

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.JournalStore
import me.rerere.rikkahub.room.RoomDecide
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject
import java.time.LocalDate

/** Days after a decision when the journal asks how it turned out. */
private const val DECISION_CHECK_DAYS = 30L

/**
 * M7e - the end of a room's blind vote: each option with its votes, how sure the members were and
 * why. "I pick this" puts the owner's decision in the journal, to be checked in a month.
 */
@Composable
fun DecideTallyCard(tally: RoomDecide.Tally, conversationId: String, modifier: Modifier = Modifier) {
    val journal: JournalStore = koinInject()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var picked by rememberSaveable(tally.question) { mutableStateOf<String?>(null) }
    val checkBy = LocalDate.now().plusDays(DECISION_CHECK_DAYS).toString()
    val savedLabel = stringResource(R.string.room_decide_saved, checkBy)
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.room_decide_title, tally.question), style = MaterialTheme.typography.titleSmall)
            if (tally.sameModel) {
                Text(
                    stringResource(R.string.room_decide_same_model),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            tally.options.forEach { option ->
                Column(modifier = Modifier.padding(top = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(option.choice, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        if (picked == null) {
                            AppQuietButton(onClick = {
                                picked = option.choice
                                scope.launch {
                                    val entry = runCatching { saveDecision(journal, option, tally.question, checkBy, conversationId) }
                                        .onFailure { android.util.Log.w("DecideTallyCard", "journal entry not saved", it) }
                                        .getOrNull()
                                    if (entry != null) toaster.show(savedLabel, type = ToastType.Success)
                                }
                            }, accent = true) { Text(stringResource(R.string.room_decide_pick)) }
                        } else if (picked == option.choice) {
                            Text(stringResource(R.string.room_decide_picked), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Text(
                        text = stringResource(R.string.room_decide_votes, option.votes, tally.voters) +
                            (option.meanConfidence?.let { " · " + stringResource(R.string.room_decide_sure, it) } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    option.reasons.take(MAX_REASONS).forEach { reason ->
                        Text("• $reason", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private const val MAX_REASONS = 3

/** The owner's pick as a journal decision, checked [checkBy]; null when the journal already holds it. */
private suspend fun saveDecision(
    journal: JournalStore,
    option: RoomDecide.Option,
    question: String,
    checkBy: String,
    conversationId: String,
) = journal.addEntry(
    statement = "Decided: ${option.choice} (${question.take(160)})",
    type = "decision",
    category = "general",
    confidence = option.meanConfidence?.let { it / 100.0 },
    checkBy = checkBy,
    sourceConversationId = conversationId,
)

