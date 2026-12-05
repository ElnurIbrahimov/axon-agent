package me.rerere.rikkahub.ui.pages.timeline

import androidx.compose.material3.LoadingIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.timeline.RecapFacts
import me.rerere.rikkahub.data.timeline.isEmpty
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

/**
 * D-9 program Phase 9 - the monthly recap: real counts from the timeline stores for the
 * selected month. Deterministic, counts-only; no LLM in this path.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecapSheet(
    vm: RecapVM,
    onDismiss: () -> Unit,
) {
    val month by vm.month.collectAsStateWithLifecycle()
    val facts by vm.recap.collectAsStateWithLifecycle()
    val loading by vm.loading.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val configuration = LocalConfiguration.current
    val monthLabel = remember(month, configuration) {
        month.format(DateTimeFormatter.ofPattern("LLLL yyyy", configuration.locales[0]))
    }
    val currentMonth = remember { YearMonth.now() }

    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                IconButton(onClick = vm::prevMonth) {
                    Icon(HugeIcons.ArrowLeft01, contentDescription = stringResource(R.string.recap_prev_month))
                }
                Text(
                    text = monthLabel,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = vm::nextMonth, enabled = month.isBefore(currentMonth)) {
                    Icon(HugeIcons.ArrowRight01, contentDescription = stringResource(R.string.recap_next_month))
                }
            }
            HorizontalDivider()
            when {
                loading -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    LoadingIndicator(modifier = Modifier.size(22.dp))
                }

                // An error used to render indistinguishably from an
                // empty month.
                error -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = stringResource(R.string.recap_load_failed),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    AppQuietButton(onClick = { vm.retry() }) {
                        Text(stringResource(R.string.retry_load))
                    }
                }

                facts.isEmpty() -> Text(
                    text = stringResource(R.string.recap_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                )

                else -> {
                    RecapStatRow(R.string.recap_chats, facts.chats.toString())
                    RecapStatRow(R.string.recap_memories, facts.memories.toString())
                    RecapStatRow(R.string.recap_artifacts, facts.artifacts.toString())
                    RecapStatRow(R.string.recap_research, facts.researchRuns.toString())
                    RecapStatRow(
                        R.string.recap_runs,
                        stringResource(R.string.recap_runs_value, facts.runsSucceeded, facts.runsFailed),
                    )
                    RecapStatRow(R.string.recap_commitments, facts.commitmentsDone.toString())
                    RecapStatRow(R.string.recap_jobs, facts.jobsFired.toString())
                }
            }
        }
    }
}

@Composable
private fun RecapStatRow(label: Int, value: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
        )
    }
}
