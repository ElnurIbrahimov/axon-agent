package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.Image01
import me.rerere.hugeicons.stroke.LockKeyhole
import me.rerere.hugeicons.stroke.MessageQuestion
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Share08
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.ui.components.message.cleanShareText
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCardRow
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.rikkahub.ui.theme.appSurfaces

/**
 * Everything that belongs to the open chat rather than the app, opened by tapping the chat
 * title: search, ask the panel, share and export as quick tiles; then rename, the per-chat memory
 * switch, the room roster and the wallpaper; then pin, lock and delete. The header keeps only
 * the menu and the new-chat button. An action passed as null is not offered.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatOptionsSheet(
    conversation: Conversation,
    settings: Settings,
    onDismiss: () -> Unit,
    onRename: () -> Unit,
    onSetMemoryOverride: (Boolean?) -> Unit,
    onOpenRoom: () -> Unit,
    onOpenWallpaper: () -> Unit,
    onSearch: (() -> Unit)? = null,
    onAskPanel: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onTogglePin: (() -> Unit)? = null,
    onLock: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    /** A 1:1 chat whose assistant has no crew: the crew chat row adds a crew member instead. */
    onAddCrewMember: (() -> Unit)? = null,
) {
    // Every row closes the sheet first, then acts (the memory switch stays: it is a toggle).
    fun closing(action: (() -> Unit)?): (() -> Unit)? = action?.let { act ->
        {
            onDismiss()
            act()
        }
    }
    AppBottomSheet(
        onDismissRequest = onDismiss,
        // Opens whole: at the sheet's first height the last rows sat under the nav bar.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        ChatOptionsContent(
            conversation = conversation,
            settings = settings,
            onRename = {
                onDismiss()
                onRename()
            },
            onSetMemoryOverride = onSetMemoryOverride,
            onOpenRoom = {
                onDismiss()
                onOpenRoom()
            },
            onOpenWallpaper = {
                onDismiss()
                onOpenWallpaper()
            },
            onSearch = closing(onSearch),
            onAskPanel = closing(onAskPanel),
            onShare = closing(onShare),
            onExport = closing(onExport),
            onTogglePin = closing(onTogglePin),
            onLock = closing(onLock),
            onDelete = closing(onDelete),
            onAddCrewMember = closing(onAddCrewMember),
            modifier = Modifier.navigationBarsPadding(),
        )
    }
}

@Composable
fun ChatOptionsContent(
    conversation: Conversation,
    settings: Settings,
    onRename: () -> Unit,
    onSetMemoryOverride: (Boolean?) -> Unit,
    onOpenRoom: () -> Unit,
    onOpenWallpaper: () -> Unit,
    modifier: Modifier = Modifier,
    onSearch: (() -> Unit)? = null,
    onAskPanel: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onTogglePin: (() -> Unit)? = null,
    onLock: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onAddCrewMember: (() -> Unit)? = null,
) {
    // The per-chat memory switch pins recall on or off for this chat; switching back to the
    // assistant's own value clears the override (inherit).
    val memoryAssistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
    val memoryEffective = conversation.memoryEnabled ?: memoryAssistant.enableMemory
    val toggleMemory = { wanted: Boolean ->
        onSetMemoryOverride(if (wanted == memoryAssistant.enableMemory) null else wanted)
    }
    val memoryState = stringResource(
        when {
            conversation.memoryEnabled == null -> R.string.memory_chat_toggle_inherit
            memoryEffective -> R.string.memory_chat_toggle_on
            else -> R.string.memory_chat_toggle_off
        }
    )
    // A crew chat shows its roster; a 1:1 chat with a crew can bring it in; one with no crew
    // adds a crew member first.
    val roomHost = conversation.roomHostId ?: conversation.assistantId
    val roomCount = RoomScheduler.members(roomHost, conversation.participants).size
    val noCrew = remember(conversation.roomMode, conversation.assistantId, settings.assistants) {
        !conversation.roomMode.isRoom && !me.rerere.rikkahub.ui.pages.chat.room.CrewChat.canBringIn(
            conversation,
            settings.assistants.firstOrNull { it.id == conversation.assistantId },
            settings.assistants,
        )
    }
    val addsCrewMember = onAddCrewMember != null && noCrew
    val roomState = when {
        conversation.roomMode.isRoom -> pluralStringResource(R.plurals.room_drawer_members, roomCount, roomCount)
        addsCrewMember -> stringResource(R.string.subagent_roster_add_label)
        else -> stringResource(R.string.room_drawer_off)
    }
    val quickActions = listOfNotNull(
        onSearch?.let { ChatQuickAction(stringResource(R.string.chat_options_search), HugeIcons.Search01, it) },
        onAskPanel?.let { ChatQuickAction(stringResource(R.string.chat_panel_action), HugeIcons.MessageQuestion, it) },
        onShare?.let { ChatQuickAction(stringResource(R.string.share), HugeIcons.Share08, it) },
        onExport?.let { ChatQuickAction(stringResource(R.string.chat_options_export), HugeIcons.Download04, it) },
    )
    // The sheet is already the card, so the kit rows sit on it directly (no card in a card).
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp)
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_message) },
            style = MaterialTheme.typography.titleLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        if (quickActions.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                quickActions.forEachIndexed { index, action ->
                    ChatQuickTile(action = action, tintIndex = index, modifier = Modifier.weight(1f))
                }
            }
        }
        AppCardRow(title = stringResource(R.string.chat_page_rename_chat), icon = HugeIcons.Edit01, tint = 0, onClick = onRename)
        AppCardRow(
            title = stringResource(R.string.memory_chat_toggle_title),
            subtitle = memoryState,
            icon = HugeIcons.AiBrain01,
            tint = 4,
            checked = memoryEffective,
            onCheckedChange = toggleMemory,
        )
        AppCardRow(
            title = stringResource(R.string.room_settings_title),
            icon = HugeIcons.UserGroup,
            tint = 5,
            status = roomState,
            onClick = if (addsCrewMember && onAddCrewMember != null) onAddCrewMember else onOpenRoom,
        )
        AppCardRow(title = stringResource(R.string.chat_wallpaper_action), icon = HugeIcons.Image01, tint = 2, onClick = onOpenWallpaper)
        onTogglePin?.let { togglePin ->
            AppCardRow(
                title = stringResource(if (conversation.isPinned) R.string.chat_options_unpin else R.string.chat_options_pin),
                icon = if (conversation.isPinned) HugeIcons.PinOff else HugeIcons.Pin,
                onClick = togglePin,
            )
        }
        onLock?.let { lock ->
            AppCardRow(title = stringResource(R.string.locked_chat_lock), icon = HugeIcons.LockKeyhole, onClick = lock)
        }
        onDelete?.let { delete ->
            AppCardRow(
                title = stringResource(R.string.chat_page_delete),
                icon = HugeIcons.Delete01,
                destructive = true,
                onClick = delete,
            )
        }
    }
}

private class ChatQuickAction(val label: String, val icon: ImageVector, val onClick: () -> Unit)

/** One of the quick tiles at the top of the sheet: a tinted icon disc over a short label. */
@Composable
private fun ChatQuickTile(action: ChatQuickAction, tintIndex: Int, modifier: Modifier = Modifier) {
    val surfaces = MaterialTheme.appSurfaces
    val (tint, onTint) = surfaces.iconTint(tintIndex)
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .pressScale(interaction)
            .clip(MaterialTheme.shapes.large)
            .background(surfaces.raised)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                role = Role.Button,
                onClick = action.onClick,
            )
            .heightIn(min = 72.dp)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(tint),
            contentAlignment = Alignment.Center,
        ) {
            Icon(action.icon, contentDescription = null, tint = onTint, modifier = Modifier.size(18.dp))
        }
        Text(
            text = action.label,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The chat as plain text for the share sheet: its title, then each message under who wrote it,
 * citations as numbered sources (see [cleanShareText]). System and tool messages are left out,
 * and so is a message with no text.
 */
internal fun chatShareText(
    title: String,
    messages: List<UIMessage>,
    userLabel: String,
    assistantLabel: (UIMessage) -> String,
): String = buildString {
    if (title.isNotBlank()) append(title.trim()).append("\n\n")
    messages.forEach { message ->
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return@forEach
        val body = cleanShareText(message.parts).trim()
        if (body.isEmpty()) return@forEach
        val label = if (message.role == MessageRole.USER) userLabel else assistantLabel(message)
        append(label).append(":\n").append(body).append("\n\n")
    }
}.trim()
