package me.rerere.rikkahub.ui.components.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * 2026-10-10 program Phase 3 - the actionable replacement for the dead-end
 * "enable the accessibility service" toast: screen capture, the workflow recorder and
 * device control all run through the service, so the failure paths route here and the
 * user lands on the in-app setup page (which itself explains + opens system settings).
 */
@Composable
fun AccessibilityRequiredDialog(
    onOpenSetup: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.accessibility_required_title)) },
        text = { Text(stringResource(R.string.accessibility_required_body)) },
        confirmButton = {
            AppPrimaryButton(onClick = onOpenSetup) {
                Text(stringResource(R.string.setting_page_accessibility_open_settings))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
