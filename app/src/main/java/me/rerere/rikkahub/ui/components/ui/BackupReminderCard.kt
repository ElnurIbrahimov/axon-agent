package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.DatabaseRestore
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.BackupReminderConfig
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.theme.appSurfaces

/** The sidebar's one-line backup reminder: shown while a backup is due, tap opens backup, X snoozes it. */
@Composable
fun BackupReminderBanner(
    settings: Settings,
    onClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val config = settings.backupReminderConfig
    val now = System.currentTimeMillis()
    if (!isBackupReminderShown(config, now)) return
    val label = if (config.lastBackupTime == 0L) {
        stringResource(R.string.backup_reminder_banner_never)
    } else {
        val days = ((now - config.lastBackupTime) / DAY_MS).toInt()
        pluralStringResource(R.plurals.backup_reminder_banner_days, days, days)
    }
    val surfaces = MaterialTheme.appSurfaces
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .background(surfaces.accentContainer)
            .clickable(onClick = onClick)
            .padding(start = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = HugeIcons.DatabaseRestore,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = surfaces.onAccentContainer,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = surfaces.onAccentContainer,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.backup_page_reminder_dismiss),
                modifier = Modifier.size(16.dp),
                tint = surfaces.onAccentContainer,
            )
        }
    }
}

/** Due (the interval has passed since the last backup) and not snoozed by a recent dismiss. */
internal fun isBackupReminderShown(config: BackupReminderConfig, now: Long): Boolean {
    val isDue = config.enabled && (now - config.lastBackupTime) > config.intervalDays * DAY_MS
    // The X persists (a day-long snooze) instead of dying with the composition and the
    // reminder re-appearing on the next launch.
    val recentlyDismissed = config.dismissedAt > 0L &&
        (now - config.dismissedAt) < REMINDER_DISMISS_SNOOZE_MS
    return isDue && !recentlyDismissed
}

private const val DAY_MS = 24L * 60 * 60 * 1000

// Dismiss snoozes the reminder for a day.
private const val REMINDER_DISMISS_SNOOZE_MS = DAY_MS
