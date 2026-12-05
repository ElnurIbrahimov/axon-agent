package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Said once after SQLite reported the chat database damaged: it was moved aside, not deleted
 * ([folder] names where), and the way back is restoring a backup from the Backup page, or
 * merging chats straight from the set-aside copy. Closing it without an answer brings it back
 * next time; Got it, Open Backup and Merge end it.
 */
@Composable
fun DatabaseSetAsideDialog(
    folder: String,
    onOpenBackup: () -> Unit,
    onMerge: () -> Unit,
    onAcknowledge: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(R.string.db_set_aside_title)) },
        text = { Text(stringResource(R.string.db_set_aside_body, folder)) },
        confirmButton = {
            AppPrimaryButton(onClick = onOpenBackup) {
                Text(stringResource(R.string.db_set_aside_open_backup))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppQuietButton(onClick = onAcknowledge) {
                    Text(stringResource(R.string.db_set_aside_dismiss))
                }
                AppQuietButton(onClick = onMerge) {
                    Text(stringResource(R.string.db_set_aside_merge))
                }
            }
        },
    )
}
