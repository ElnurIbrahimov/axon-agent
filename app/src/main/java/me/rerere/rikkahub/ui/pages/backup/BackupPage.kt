package me.rerere.rikkahub.ui.pages.backup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.ui.pages.backup.components.BackupDialog
import me.rerere.rikkahub.ui.pages.backup.tabs.BackupHome
import me.rerere.rikkahub.ui.pages.backup.tabs.S3Tab
import me.rerere.rikkahub.ui.pages.backup.tabs.WebDavTab
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.minus
import org.koin.androidx.compose.koinViewModel

@Composable
fun BackupPage(vm: BackupVM = koinViewModel()) {
    var showRestartDialog by remember { mutableStateOf(false) }
    // A fresh install gets a restore hint right on the Backup page.
    val conversationDao: ConversationDAO = org.koin.compose.koinInject()
    val isEmptyInstall by androidx.compose.runtime.produceState(initialValue = false) {
        value = runCatching { conversationDao.countAll() == 0 }.getOrDefault(false)
    }

    AppPage(title = stringResource(R.string.backup_page_title)) { padding ->
        BackupHome(
            vm = vm,
            contentPadding = padding,
            onShowRestartDialog = { showRestartDialog = true },
            header = if (isEmptyInstall) {
                { FirstRunCard() }
            } else {
                null
            },
        )
    }

    if (showRestartDialog) {
        BackupDialog()
    }
}

@Composable
private fun FirstRunCard() {
    AppCard(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.appSurfaces.accentContainer,
        contentPadding = PaddingValues(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.backup_first_run_card_title),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = stringResource(R.string.backup_first_run_card_body),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Where a cloud backup goes: a WebDAV server or an S3 bucket. */
enum class CloudTarget { WEBDAV, S3 }

/** One cloud target's own screen, opened from the Cloud rows on the Backup page. */
@Composable
fun CloudBackupPage(target: CloudTarget, vm: BackupVM = koinViewModel()) {
    var showRestartDialog by remember { mutableStateOf(false) }
    val title = stringResource(
        when (target) {
            CloudTarget.WEBDAV -> R.string.backup_page_webdav_backup
            CloudTarget.S3 -> R.string.backup_page_s3_backup
        }
    )
    AppPage(title = title) { padding ->
        // The tab content keeps its own 16dp margin, so the page takes the side insets only.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding)),
        ) {
            when (target) {
                CloudTarget.WEBDAV -> WebDavTab(vm = vm, onShowRestartDialog = { showRestartDialog = true })
                CloudTarget.S3 -> S3Tab(vm = vm, onShowRestartDialog = { showRestartDialog = true })
            }
        }
    }
    if (showRestartDialog) {
        BackupDialog()
    }
}
