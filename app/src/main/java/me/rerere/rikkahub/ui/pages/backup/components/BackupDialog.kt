package me.rerere.rikkahub.ui.pages.backup.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.utils.AppRestart

/** Seconds the staged-restore dialog shows before the app restarts by itself. */
internal const val RESTORE_RESTART_SECONDS = 8

/**
 * A restore is staged and the database it replaces takes no more writes: the app restarts by
 * itself after a short countdown (or at once on the button) to install it.
 */
@Composable
fun BackupDialog() {
    val context = LocalContext.current
    var left by remember { mutableIntStateOf(RESTORE_RESTART_SECONDS) }
    LaunchedEffect(Unit) {
        while (left > 0) {
            delay(1_000)
            left--
        }
        AppRestart.now(context)
    }
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = {},
        title = { Text(stringResource(R.string.backup_page_restart_app)) },
        text = {
            Text(
                stringResource(R.string.backup_page_restart_desc) + " " +
                    stringResource(R.string.backup_page_restart_countdown, left) + "\n\n" +
                    stringResource(R.string.backup_page_restart_followups),
            )
        },
        confirmButton = {
            AppPrimaryButton(onClick = { AppRestart.now(context) }) {
                Text(stringResource(R.string.backup_page_restart_now))
            }
        },
    )
}
