package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.db.entity.ChatBinListRow
import me.rerere.rikkahub.data.db.entity.ChatBinReason
import me.rerere.rikkahub.data.lock.LockedChats
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.utils.switchToChatPage
import kotlin.uuid.Uuid

/** The drawer row into "Recently deleted"; shown only when a chat waits there. */
@Composable
internal fun ChatBinRow(count: Int, onOpen: () -> Unit) {
    if (count <= 0) return
    SidebarRow(
        icon = HugeIcons.Delete01,
        label = stringResource(R.string.chat_bin_row, count),
        onClick = onOpen,
    )
}

/** "Recently deleted": every chat deleted in the last 30 days, each with Restore and Delete forever. */
@Composable
internal fun ChatBinSheet(drawerVm: ChatDrawerVM, navController: Navigator, onDismiss: () -> Unit) {
    val rows by remember(drawerVm) { drawerVm.binEntries() }.collectAsStateWithLifecycle(initialValue = null)
    val memoryBins by drawerVm.memoryBins.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(drawerVm) { drawerVm.loadMemoryBins() }
    val locked by LockedChats.ids.collectAsStateWithLifecycle()
    val toaster = LocalToaster.current
    val restoredText = stringResource(R.string.chat_bin_restored)
    val resources = androidx.compose.ui.platform.LocalResources.current
    val lockedTitle = stringResource(R.string.chat_bin_locked_title)
    // The drawer's name for an untitled chat, so the same chat is called the same here.
    val untitled = stringResource(R.string.chat_page_new_message)
    var pendingForever by remember { mutableStateOf<ChatBinListRow?>(null) }
    fun shownTitle(row: ChatBinListRow) = when {
        row.conversationId in locked -> lockedTitle
        else -> row.title.ifBlank { untitled }
    }

    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.chat_bin_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.chat_bin_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val list = rows
            when {
                list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    androidx.compose.material3.LoadingIndicator()
                }
                list.isEmpty() && memoryBins.isEmpty() -> Text(
                    stringResource(R.string.chat_bin_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // A deleted assistant's memories, next to its chats: nothing else lists them.
                    items(memoryBins, key = { "memories-" + it.assistantId }) { bin ->
                        MemoryBinCard(
                            bin = bin,
                            onRestore = {
                                drawerVm.restoreMemoryBin(bin) { count, intoShared ->
                                    toaster.show(
                                        resources.getQuantityString(
                                            if (intoShared) R.plurals.chat_bin_memories_restored_shared else R.plurals.chat_bin_memories_restored,
                                            count,
                                            count,
                                        ),
                                    )
                                }
                            },
                        )
                    }
                    items(list, key = { it.conversationId }) { row ->
                        ChatBinCard(
                            row = row,
                            title = shownTitle(row),
                            onRestore = {
                                drawerVm.restoreFromBin(Uuid.parse(row.conversationId)) { back ->
                                    onDismiss()
                                    switchToChatPage(navController, back)
                                    toaster.show(restoredText)
                                }
                            },
                            onDeleteForever = { pendingForever = row },
                        )
                    }
                }
            }
        }
    }

    AppConfirmDialog(
        show = pendingForever != null,
        title = stringResource(R.string.chat_bin_delete_forever),
        confirmText = stringResource(R.string.chat_bin_delete_forever),
        dismissText = stringResource(R.string.cancel),
        destructive = true,
        onConfirm = {
            pendingForever?.let { drawerVm.deleteForever(Uuid.parse(it.conversationId)) }
            pendingForever = null
        },
        onDismiss = { pendingForever = null },
    ) {
        pendingForever?.let { Text(stringResource(R.string.chat_bin_delete_forever_confirm, shownTitle(it))) }
    }
}

/** A deleted assistant's memories: whose, how many, when; Restore brings them all back. */
@Composable
private fun MemoryBinCard(bin: DeletedAssistantMemories, onRestore: () -> Unit) {
    val ago = android.text.format.DateUtils.getRelativeTimeSpanString(bin.deletedAt).toString()
    val title = bin.name?.let { stringResource(R.string.chat_bin_memories_of, it) } ?: stringResource(R.string.chat_bin_memories_unnamed)
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = androidx.compose.ui.res.pluralStringResource(R.plurals.chat_bin_memories_detail, bin.count, bin.count, ago),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppQuietButton(onClick = onRestore) {
                    Text(stringResource(R.string.chat_bin_restore))
                }
            }
        }
    }
}

@Composable
private fun ChatBinCard(row: ChatBinListRow, title: String, onRestore: () -> Unit, onDeleteForever: () -> Unit) {
    val withAssistant = stringResource(R.string.chat_bin_with_assistant)
    val ago = android.text.format.DateUtils.getRelativeTimeSpanString(row.deletedAt).toString()
    val detail = listOfNotNull(
        row.assistantName.ifBlank { null },
        ago,
        withAssistant.takeIf { ChatBinReason.of(row.reason) == ChatBinReason.ASSISTANT_DELETED },
    ).joinToString(" · ")
    AppCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppQuietButton(onClick = onDeleteForever, contentColor = MaterialTheme.colorScheme.error) {
                    Text(stringResource(R.string.chat_bin_delete_forever))
                }
                AppQuietButton(onClick = onRestore) {
                    Text(stringResource(R.string.chat_bin_restore))
                }
            }
        }
    }
}
