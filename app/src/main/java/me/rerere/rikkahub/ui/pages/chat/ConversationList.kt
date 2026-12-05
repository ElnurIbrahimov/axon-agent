package me.rerere.rikkahub.ui.pages.chat

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.LockKeyhole
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Forward02
import me.rerere.hugeicons.stroke.Pin
import me.rerere.hugeicons.stroke.PinOff
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.PencilEdit01
import androidx.compose.animation.AnimatedVisibility
import me.rerere.rikkahub.ui.modifier.pressScale
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem

/**
 * Represents different types of items in the conversation list
 */
sealed class ConversationListItem {
    /** A section heading: Pinned (only while a chat is pinned), then Recents. */
    data class SectionHeader(val section: ChatSection) : ConversationListItem()
    data class Item(
        val conversation: Conversation
    ) : ConversationListItem()
}

/**
 * The list row of conversation [id]. The drawer's header is the first row, so the open chat's own
 * index scrolled to the row above it (and one placeholder off while pages were still loading).
 */
internal fun lazyIndexOfConversation(items: List<ConversationListItem?>, id: Uuid, hasHeader: Boolean): Int {
    val index = items.indexOfFirst { (it as? ConversationListItem.Item)?.conversation?.id == id }
    return if (index < 0) -1 else index + if (hasHeader) 1 else 0
}

@Composable
fun ColumnScope.ConversationList(
    currentId: Uuid,
    conversations: LazyPagingItems<ConversationListItem>,
    conversationJobs: Collection<Uuid>,
    listState: LazyListState,
    modifier: Modifier = Modifier,
    /** U1 - chats whose reply waits on the owner: their rows wear an amber ring. */
    waitingIds: Collection<Uuid> = emptySet(),
    /** True while the list shows search results: an empty list then says nothing matched. */
    searching: Boolean = false,
    onClick: (Conversation) -> Unit = {},
    onDelete: (Conversation) -> Unit = {},
    onRename: (Conversation) -> Unit = {},
    onPin: (Conversation) -> Unit = {},
    onMoveToAssistant: (Conversation) -> Unit = {},
    onMoveToFolder: (Conversation) -> Unit = {},
    onLock: (Conversation) -> Unit = {},
    onToggleEphemeral: (Conversation) -> Unit = {},
    /** fix 2026-10-15 - the drawer passes its whole pre-list stack here so it scrolls
     *  with the conversations (one natural scroll; nothing crushes or hides). */
    headerContent: (@Composable () -> Unit)? = null,
) {
    var hasScrolledToCurrent by remember(currentId) { mutableStateOf(false) }

    LaunchedEffect(currentId, conversations.itemCount, hasScrolledToCurrent) {
        if (hasScrolledToCurrent) return@LaunchedEffect
        val currentIndex = lazyIndexOfConversation(conversations.itemSnapshotList, currentId, hasHeader = headerContent != null)
        if (currentIndex >= 0) {
            val isVisible = listState.layoutInfo.visibleItemsInfo.any { it.index == currentIndex }
            if (!isVisible) {
                listState.scrollToItem(currentIndex)
            }
            hasScrolledToCurrent = true
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        headerContent?.let { header ->
            item(key = "drawer_header") { header() }
        }
        if (conversations.itemCount == 0) {
            item {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Text(
                        text = stringResource(id = if (searching) R.string.chat_page_no_conversations_match else R.string.chat_page_no_conversations),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        items(
            count = conversations.itemCount,
            key = conversations.itemKey { item ->
                when (item) {
                    is ConversationListItem.SectionHeader -> "section_${item.section.name}"
                    is ConversationListItem.Item -> item.conversation.id.toString()
                }
            }
        ) { index ->
            when (val item = conversations[index]) {
                is ConversationListItem.SectionHeader -> SectionHeaderItem(section = item.section, modifier = Modifier.animateItem())

                is ConversationListItem.Item -> {
                    ConversationItem(
                        conversation = item.conversation,
                        selected = item.conversation.id == currentId,
                        loading = item.conversation.id in conversationJobs,
                        waiting = item.conversation.id in waitingIds,
                        onClick = onClick,
                        onDelete = onDelete,
                        onRename = onRename,
                        onPin = onPin,
                        onMoveToAssistant = onMoveToAssistant,
                        onMoveToFolder = onMoveToFolder,
                        onLock = onLock,
                        onToggleEphemeral = onToggleEphemeral,
                        modifier = Modifier.animateItem()
                    )
                }

                null -> {
                    // Placeholder for loading state
                }
            }
        }
    }
}

@Composable
private fun SectionHeaderItem(section: ChatSection, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(top = 14.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (section == ChatSection.Pinned) {
            Icon(
                imageVector = HugeIcons.Pin,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.size(6.dp))
        }
        Text(
            text = stringResource(section.labelRes()),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ConversationItem(
    conversation: Conversation,
    selected: Boolean,
    loading: Boolean,
    modifier: Modifier = Modifier,
    waiting: Boolean = false,
    onToggleEphemeral: (Conversation) -> Unit = {},
    onDelete: (Conversation) -> Unit = {},
    onRename: (Conversation) -> Unit = {},
    onPin: (Conversation) -> Unit = {},
    onMoveToAssistant: (Conversation) -> Unit = {},
    onMoveToFolder: (Conversation) -> Unit = {},
    onLock: (Conversation) -> Unit = {},
    onClick: (Conversation) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focusManager = LocalFocusManager.current
    var showDropdownMenu by remember {
        mutableStateOf(false)
    }
    val highlight by animateColorAsState(
        if (selected) MaterialTheme.appSurfaces.raised else MaterialTheme.appSurfaces.raised.copy(alpha = 0f),
        tween(180),
        label = "chatRowHighlight",
    )
    Box(
        // Flat row; the current chat sits on a soft highlight pill.
        modifier = modifier
            .pressScale(interactionSource)
            .padding(horizontal = 4.dp)
            .clip(MaterialTheme.shapes.small)
            // TalkBack hears which chat is open.
            .semantics { this.selected = selected }
            .background(highlight)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                onClick = { onClick(conversation) },
                onLongClick = {
                    // Also clear chat input focus when the drawer is permanently visible.
                    focusManager.clearFocus(force = true)
                    showDropdownMenu = true
                }
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // U1 - a chat that waits on the owner wears an amber ring round its mark.
            val waitingDescription = stringResource(R.string.waiting_on_you_title)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(26.dp)
                    .then(
                        if (waiting) {
                            Modifier
                                .border(1.5.dp, androidx.compose.ui.graphics.Color(me.rerere.rikkahub.ui.overlay.OverlayStyle.AMBER), CircleShape)
                                .semantics { contentDescription = waitingDescription }
                        } else {
                            Modifier
                        },
                    ),
            ) {
                Icon(
                    imageVector = HugeIcons.BubbleChat,
                    contentDescription = null,
                    modifier = Modifier.size(if (waiting) 16.dp else 20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(6.dp))
            Text(
                text = conversation.title.ifBlank { stringResource(id = R.string.chat_page_new_message) },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // fix 2026-10-15 - the title must shrink FIRST: with no weight it claimed
                // the whole row and starved the time label, which wrapped mid-token on
                // device ("21h" rendered as "2" over "1h").
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            )

            // Compact relative time so recency reads at a glance.
            val updatedLabel = relativeUpdatedLabel(conversation.updateAt)
            if (updatedLabel.isNotEmpty()) {
                Text(
                    text = updatedLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            // 置顶图标
            AnimatedVisibility(conversation.isPinned) {
                Icon(
                    imageVector = HugeIcons.Pin,
                    contentDescription = stringResource(R.string.accessibility_pinned),
                    modifier = Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(loading) {
                val loadingDescription = stringResource(R.string.accessibility_loading)
                // The pulse is read in the layer block only, so it redraws without recomposing.
                val pulse = if (rememberReducedMotion()) {
                    null
                } else {
                    rememberInfiniteTransition(label = "runningDot").animateFloat(
                        initialValue = 0.35f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
                        label = "runningDotAlpha",
                    )
                }
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(6.dp)
                        .graphicsLayer { alpha = pulse?.value ?: 1f }
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                        .semantics { contentDescription = loadingDescription }
                )
            }
            // A reply finished while this chat was not open.
            AnimatedVisibility(conversation.unread && !loading && !selected) {
                val unreadDescription = stringResource(R.string.chat_unread_reply)
                Box(
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.tertiary)
                        .semantics { contentDescription = unreadDescription }
                )
            }
            AppDropdownMenu(
                expanded = showDropdownMenu,
                onDismissRequest = { showDropdownMenu = false },
            ) {
                AppMenuItem(
                    text = {
                        Text(
                            if (conversation.isPinned) stringResource(R.string.unpin_chat) else stringResource(R.string.pin_chat)
                        )
                    },
                    onClick = {
                        onPin(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(
                            if (conversation.isPinned) HugeIcons.PinOff else HugeIcons.Pin,
                            null
                        )
                    }
                )

                AppMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (conversation.isEphemeral) {
                                    R.string.incognito_exit
                                } else {
                                    R.string.incognito_enter
                                },
                            ),
                        )
                    },
                    onClick = {
                        onToggleEphemeral(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(HugeIcons.ViewOff, null)
                    }
                )

                // Behind a fingerprint or PIN; it leaves the lists until unlocked.
                AppMenuItem(
                    text = { Text(stringResource(R.string.locked_chat_lock)) },
                    onClick = {
                        onLock(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = { Icon(HugeIcons.LockKeyhole, null) }
                )

                AppMenuItem(
                    text = {
                        Text(stringResource(id = R.string.chat_page_rename_chat))
                    },
                    onClick = {
                        onRename(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(HugeIcons.PencilEdit01, null)
                    }
                )

                AppMenuItem(
                    text = {
                        Text(stringResource(R.string.chat_page_move_to_assistant))
                    },
                    onClick = {
                        onMoveToAssistant(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(HugeIcons.Forward02, null)
                    }
                )

                AppMenuItem(
                    text = {
                        Text(stringResource(R.string.chat_page_move_to_folder))
                    },
                    onClick = {
                        onMoveToFolder(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(HugeIcons.Folder01, null)
                    }
                )

                AppMenuItem(
                    destructive = true,
                    text = {
                        Text(stringResource(id = R.string.chat_page_delete))
                    },
                    onClick = {
                        onDelete(conversation)
                        showDropdownMenu = false
                    },
                    leadingIcon = {
                        Icon(HugeIcons.Delete01, null)
                    }
                )
            }
        }
    }
}

/**
 * Compact relative time for drawer rows: minutes/hours/days up to a week,
 * then a short local date. A just-touched chat renders nothing (the title says enough).
 */
private fun relativeUpdatedLabel(updateAt: java.time.Instant, nowMs: Long = System.currentTimeMillis()): String {
    val minutes = ((nowMs - updateAt.toEpochMilli()).coerceAtLeast(0L)) / 60_000
    return when {
        minutes < 1 -> ""
        minutes < 60 -> "${minutes}m"
        minutes < 24 * 60 -> "${minutes / 60}h"
        minutes < 7 * 24 * 60 -> "${minutes / (24 * 60)}d"
        else -> java.time.format.DateTimeFormatter.ofPattern("MMM d")
            .withLocale(java.util.Locale.getDefault())
            .format(updateAt.atZone(java.time.ZoneId.systemDefault()))
    }
}
