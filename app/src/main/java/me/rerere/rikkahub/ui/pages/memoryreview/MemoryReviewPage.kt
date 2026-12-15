package me.rerere.rikkahub.ui.pages.memoryreview

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Brain02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.ReviewPick
import me.rerere.rikkahub.data.ai.memory.ReviewReason
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/**
 * The weekly "What I know about you" check: a few memory cards, each Keep, Edit or Forget. The
 * Memory review tab of the Me page: the undo snackbar is the page's (its flow runs in the page's
 * [scope], so a tab switch does not cancel it), and People and the open loops switch tabs in place.
 */
@Composable
fun MemoryReviewBody(
    padding: PaddingValues,
    snackbar: SnackbarHostState,
    scope: CoroutineScope,
    onOpenPeople: () -> Unit,
    onOpenCommitments: () -> Unit,
    /** After Done; null leaves the page (opened on its own), a tab of the Me page stays there. */
    onDone: (() -> Unit)? = null,
    vm: MemoryReviewVM = koinViewModel(),
) {
    val picks by vm.picks.collectAsStateWithLifecycle()
    val twoPeople by vm.twoPeople.collectAsStateWithLifecycle()
    val stillOpen by vm.stillOpen.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    var editing by remember { mutableStateOf<ReviewPick?>(null) }
    val forgotText = stringResource(R.string.memory_undo_deleted)
    val undoText = stringResource(R.string.memory_undo_action)

    val list = picks
    when {
        list == null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            LoadingIndicator()
        }
        list.isEmpty() && stillOpen.isEmpty() -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            EmptyState(icon = HugeIcons.Brain02, text = stringResource(R.string.memory_review_week_empty))
        }
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = padding + PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // M4 - a name that may be two people is the owner's call, on the People tab.
            if (twoPeople.isNotEmpty()) {
                item(key = "two-people") {
                    me.rerere.rikkahub.ui.components.ui.AppCard(
                        onClick = onOpenPeople,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.memory_review_two_people, twoPeople.joinToString(", ")),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            item(key = "intro") {
                Text(
                    text = stringResource(R.string.memory_review_week_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            items(list, key = { it.memory.id }) { pick ->
                ReviewCard(
                    pick = pick,
                    onKeep = { vm.keep(pick) },
                    onPin = { pin -> vm.answerPin(pick, pin) },
                    onMerge = { vm.merge(pick) },
                    onEdit = { editing = pick },
                    onForget = {
                        vm.forget(pick)
                        scope.launch {
                            val result = snackbar.showSnackbar(forgotText, undoText, duration = SnackbarDuration.Short)
                            if (result == SnackbarResult.ActionPerformed) vm.undoForget(pick.memory)
                        }
                    },
                    modifier = Modifier.animateItem(),
                )
            }
            // T3 - the week's look back: the oldest loops with no date, to close or date.
            if (stillOpen.isNotEmpty()) {
                item(key = "still-open") {
                    me.rerere.rikkahub.ui.components.ui.AppSectionHeader(text = stringResource(R.string.today_still_open))
                }
                items(stillOpen, key = { "s-" + it.id }) { row ->
                    me.rerere.rikkahub.ui.pages.today.StillOpenRow(
                        item = row,
                        onDone = { vm.markDone(row.id) },
                        onSnooze = { vm.snoozeTomorrow(row.id) },
                        onSetDate = { days -> vm.setDate(row.id, days) },
                        onOpen = onOpenCommitments,
                        modifier = Modifier.animateItem(),
                    )
                }
            }
            item(key = "done") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    AppQuietButton(onClick = {
                        vm.finish()
                        onDone?.invoke() ?: nav.popBackStack()
                    }) { Text(stringResource(R.string.memory_review_week_done)) }
                }
            }
        }
    }

    editing?.let { pick ->
        EditMemoryDialog(
            initial = pick.memory.content,
            onDismiss = { editing = null },
            onSave = { text ->
                vm.edit(pick, text)
                editing = null
            },
        )
    }
}

@Composable
private fun ReviewCard(
    pick: ReviewPick,
    onKeep: () -> Unit,
    onPin: (Boolean) -> Unit,
    onMerge: () -> Unit,
    onEdit: () -> Unit,
    onForget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = reasonLabel(pick),
                style = MaterialTheme.typography.labelSmall,
                color = if (pick.reason == ReviewReason.CONFLICT || pick.reason == ReviewReason.OUTDATED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(pick.memory.content, style = MaterialTheme.typography.bodyMedium)
            val other = pick.other
            if (pick.reason == ReviewReason.OUTDATED && other != null) {
                Text(
                    text = stringResource(R.string.memory_review_newer, other.content),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (pick.reason == ReviewReason.DUPLICATE && other != null) {
                Text(
                    text = stringResource(R.string.memory_review_duplicate_of, other.content),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                ) {
                    AppQuietButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                    AppQuietButton(onClick = onKeep) { Text(stringResource(R.string.memory_review_keep_both)) }
                    AppPrimaryButton(onClick = onMerge) { Text(stringResource(R.string.memory_review_merge)) }
                }
            } else if (pick.reason == ReviewReason.PIN) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                ) {
                    AppQuietButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                    AppQuietButton(onClick = { onPin(false) }) { Text(stringResource(R.string.memory_review_dont_pin)) }
                    AppPrimaryButton(onClick = { onPin(true) }) { Text(stringResource(R.string.memory_review_pin)) }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                ) {
                    AppQuietButton(onClick = onForget) { Text(stringResource(R.string.memory_review_forget)) }
                    AppQuietButton(onClick = onEdit) { Text(stringResource(R.string.edit)) }
                    AppPrimaryButton(onClick = onKeep) {
                        Text(stringResource(if (pick.reason == ReviewReason.OUTDATED) R.string.memory_review_still_true else R.string.memory_review_keep))
                    }
                }
            }
        }
    }
}

@Composable
private fun reasonLabel(pick: ReviewPick): String = when (pick.reason) {
    ReviewReason.OUTDATED -> stringResource(R.string.memory_review_reason_outdated)
    ReviewReason.CONFLICT -> stringResource(R.string.memory_review_reason_conflict)
    ReviewReason.PIN -> stringResource(R.string.memory_review_reason_pin)
    ReviewReason.DUPLICATE -> stringResource(R.string.memory_review_reason_duplicate)
    ReviewReason.NEW -> stringResource(R.string.memory_review_reason_new)
    ReviewReason.STALE -> stringResource(R.string.memory_review_reason_stale)
    ReviewReason.USED -> stringResource(R.string.memory_review_reason_used, pick.memory.usedCount.toString())
}

@Composable
private fun EditMemoryDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        title = { Text(stringResource(R.string.edit)) },
        text = {
            AppTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth())
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onSave(text) }, enabled = text.isNotBlank() && text.trim() != initial.trim()) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
