package me.rerere.rikkahub.ui.pages.backup.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.data.lock.LockSession
import me.rerere.rikkahub.data.sync.browsableTitle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.sync.BackupBrowser
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.data.sync.includedOf
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.StickyHeader
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.only
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@Composable
fun BackupBrowserPage(
    path: String,
    salvage: Boolean = false,
    setAsideFolder: String = "",
    vm: BackupBrowserVM = koinViewModel(parameters = { parametersOf(path, salvage, setAsideFolder) }),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val selectedConversations by vm.selectedConversations.collectAsStateWithLifecycle()
    val selectedAssistants by vm.selectedAssistants.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val mergeFinishing by vm.mergeFinishing.collectAsStateWithLifecycle()
    val result by vm.result.collectAsStateWithLifecycle()

    AppPage(title = stringResource(R.string.backup_browse_title)) { padding ->
        when (val current = state) {
            is UiState.Loading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                CircularWavyProgressIndicator()
            }

            is UiState.Error -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(vertical = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(R.string.backup_page_restore_failed, current.error.message ?: ""))
            }

            is UiState.Success -> BrowserContent(
                info = current.data,
                selectedConversations = selectedConversations,
                selectedAssistants = selectedAssistants,
                importing = importing,
                mergeFinishing = importing || mergeFinishing,
                onToggleConversation = vm::toggleConversation,
                onToggleAssistant = vm::toggleAssistant,
                onSelectAll = vm::selectAllConversations,
                onClearSelection = vm::clearSelection,
                onImport = vm::importSelected,
                contentPadding = padding,
            )

            UiState.Idle -> Unit
        }
    }

    result?.let { summary ->
        ImportResultDialog(summary = summary, onDismiss = vm::dismissResult)
    }
}

@Composable
private fun BrowserContent(
    info: BackupBrowser.ArchiveInfo,
    selectedConversations: Set<String>,
    selectedAssistants: Set<String>,
    importing: Boolean,
    /** A merge, this page's or one a page closed mid-merge left running, has not ended yet. */
    mergeFinishing: Boolean,
    onToggleConversation: (String) -> Unit,
    onToggleAssistant: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onImport: () -> Unit,
    contentPadding: PaddingValues,
) {
    var query by remember { mutableStateOf("") }
    // A locked chat's title stays hidden (and unsearchable) until he unlocks the locked chats.
    val unlocked by LockSession.unlocked.collectAsStateWithLifecycle()
    val filtered = remember(info.conversations, query, unlocked) {
        if (query.isBlank()) info.conversations
        else info.conversations.filter { browsableTitle(it, unlocked)?.contains(query, ignoreCase = true) == true }
    }
    val selectedCount = selectedConversations.size + selectedAssistants.size

    // The list starts below the bar, so the sticky headers stop under it, not behind it; the
    // side and bottom padding sit inside the list, where the card shadows have room.
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(contentPadding.only(top = true)),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        contentPadding = contentPadding.only(start = true, end = true, bottom = true) + PaddingValues(vertical = 16.dp),
    ) {
        item {
            AppCardGroup {
                item(
                    headlineContent = { Text(stringResource(R.string.backup_browse_created)) },
                    supportingContent = {
                        Text(formatTimestamp(info.createdAtEpochMs))
                    },
                )
                includedOf(info)?.let { included ->
                    item(
                        headlineContent = { Text(stringResource(R.string.backup_browse_contents)) },
                        supportingContent = {
                            val yes = stringResource(R.string.backup_browse_yes)
                            val no = stringResource(R.string.backup_browse_no)
                            Text(
                                stringResource(
                                    R.string.backup_browse_contents_desc,
                                    included.conversations,
                                    included.assistants,
                                    if (included.files) yes else no,
                                    if (included.credentials) yes else no,
                                )
                            )
                        },
                    )
                }
            }
        }

        if (info.assistants.isNotEmpty()) {
            item {
                StickyHeader {
                    Text(stringResource(R.string.backup_browse_assistants, info.assistants.size))
                }
            }
            item {
                AppCardGroup {
                    for (assistant in info.assistants) {
                        item(
                            onClick = if (!assistant.exists) {
                                { onToggleAssistant(assistant.id) }
                            } else null,
                            headlineContent = {
                                // The nameless built-in assistant, as the app names it everywhere else.
                                Text(RoomText.memberName(assistant.name, stringResource(R.string.assistant_page_default_assistant)))
                            },
                            supportingContent = {
                                if (assistant.exists) {
                                    Text(
                                        stringResource(R.string.backup_browse_already),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            },
                            trailingContent = {
                                Checkbox(
                                    checked = assistant.id in selectedAssistants,
                                    enabled = !assistant.exists,
                                    onCheckedChange = { onToggleAssistant(assistant.id) },
                                )
                            },
                        )
                    }
                }
            }
        }

        item {
            StickyHeader {
                Text(stringResource(R.string.backup_browse_conversations, filtered.size))
            }
        }

        item {
            AppCardGroup {
                item(
                    headlineContent = {},
                    supportingContent = {
                        AppTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            labelText = stringResource(R.string.backup_browse_search),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
                item(
                    headlineContent = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AppQuietButton(onClick = onSelectAll, accent = true) {
                                Text(stringResource(R.string.backup_browse_select_all))
                            }
                            AppQuietButton(onClick = onClearSelection) {
                                Text(stringResource(R.string.backup_browse_clear))
                            }
                        }
                    },
                )
            }
        }

        if (filtered.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.backup_browse_nothing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(filtered, key = { it.id }) { conversation ->
                ConversationRow(
                    conversation = conversation,
                    title = browsableTitle(conversation, unlocked),
                    selected = conversation.id in selectedConversations,
                    onToggle = { onToggleConversation(conversation.id) },
                )
            }
        }

        item {
            AppPrimaryButton(
                onClick = onImport,
                enabled = selectedCount > 0 && !importing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (importing) {
                    CircularWavyProgressIndicator(modifier = Modifier.size(20.dp))
                } else {
                    Text(stringResource(R.string.backup_browse_import, selectedCount))
                }
            }
        }

        if (mergeFinishing) {
            item {
                Text(
                    text = stringResource(R.string.backup_browse_merge_finishing),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ConversationRow(
    conversation: BackupBrowser.ConversationItem,
    /** Null while the chat is locked. */
    title: String?,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    AppCardGroup {
        item(
            onClick = if (!conversation.exists) onToggle else null,
            headlineContent = {
                Text(
                    when {
                        title == null -> stringResource(R.string.locked_chat_title)
                        else -> title.ifBlank { stringResource(R.string.stats_page_untitled) }
                    },
                )
            },
            supportingContent = {
                Column {
                    Text(formatTimestamp(conversation.updateAt))
                    Text(pluralStringResource(R.plurals.backup_browse_messages, conversation.messageCount, conversation.messageCount))
                    if (conversation.exists) {
                        Text(
                            stringResource(R.string.backup_browse_already),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            trailingContent = {
                Checkbox(
                    checked = selected,
                    enabled = !conversation.exists,
                    onCheckedChange = { onToggle() },
                )
            },
        )
    }
}

@Composable
private fun ImportResultDialog(summary: BrowserImportResult, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_browse_result_title)) },
        text = {
            Text(
                stringResource(
                    R.string.backup_browse_result_body,
                    summary.conversationsImported,
                    summary.assistantsImported,
                    summary.conversationsSkipped,
                    summary.conversationsFailed,
                )
            )
        },
        confirmButton = {
            AppPrimaryButton(onClick = onDismiss) { Text(stringResource(R.string.confirm)) }
        },
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
    )
}

private fun formatTimestamp(epochMs: Long): String =
    LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneId.systemDefault()).format(DATE_FORMAT)
