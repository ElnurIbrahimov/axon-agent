package me.rerere.rikkahub.ui.pages.today

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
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
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppStrikeText

/**
 * T3 - one undated open loop ("Still open"), on Today and in the weekly review: Done, Snooze
 * (back tomorrow) and Set a date (tomorrow or next week, at 09:00, then it rings like any dated
 * to-do).
 */
@Composable
internal fun StillOpenRow(
    item: CommitmentEntity,
    onDone: () -> Unit,
    onSnooze: () -> Unit,
    onSetDate: (daysFromNow: Long) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var done by remember(item.id) { mutableStateOf(false) }
    var dateMenu by remember(item.id) { mutableStateOf(false) }
    AppCard(
        modifier = modifier.fillMaxWidth(),
        onClick = onOpen,
        contentPadding = PaddingValues(start = 4.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AppCheck(
                checked = done,
                onCheckedChange = { checked ->
                    if (checked && !done) {
                        done = true
                        onDone()
                    }
                },
            )
            Column(modifier = Modifier.weight(1f).padding(vertical = 10.dp)) {
                AppStrikeText(text = item.text, struck = done, style = MaterialTheme.typography.bodyLarge)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AppQuietButton(onClick = onSnooze, enabled = !done) {
                        Text(stringResource(R.string.commitments_snooze_day))
                    }
                    Box {
                        AppQuietButton(onClick = { dateMenu = true }, enabled = !done) {
                            Text(stringResource(R.string.today_still_open_set_date))
                        }
                        AppDropdownMenu(expanded = dateMenu, onDismissRequest = { dateMenu = false }) {
                            AppMenuItem(
                                text = { Text(stringResource(R.string.commitments_due_tomorrow)) },
                                onClick = {
                                    dateMenu = false
                                    onSetDate(1)
                                },
                            )
                            AppMenuItem(
                                text = { Text(stringResource(R.string.commitments_due_next_week)) },
                                onClick = {
                                    dateMenu = false
                                    onSetDate(7)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
