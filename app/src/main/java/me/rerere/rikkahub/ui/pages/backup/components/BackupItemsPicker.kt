package me.rerere.rikkahub.ui.pages.backup.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R

/**
 * The backup-item chips of a backup target, and the credentials warning under them once
 * credentials are ticked. The chips wrap as whole words (four equal segments broke "Workspace
 * files" mid-word on a phone), and the warning sits below them, never beside them.
 */
@Composable
internal fun <T> BackupItemsPicker(
    entries: List<T>,
    selected: Collection<T>,
    label: @Composable (T) -> String,
    showCredentialsWarning: Boolean,
    onCheckedChange: (item: T, checked: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            entries.forEach { item ->
                val checked = item in selected
                AppFilterChip(
                    selected = checked,
                    onClick = { onCheckedChange(item, !checked) },
                    label = { Text(label(item)) },
                )
            }
        }
        if (showCredentialsWarning) {
            Text(
                text = stringResource(R.string.backup_page_credentials_warning),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
