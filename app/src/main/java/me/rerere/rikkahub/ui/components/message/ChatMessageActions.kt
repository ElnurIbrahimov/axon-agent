package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.uuid.Uuid
import kotlinx.coroutines.delay
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Edit01
import me.rerere.hugeicons.stroke.FavouriteCircle
import me.rerere.hugeicons.stroke.GitFork
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Share04
import me.rerere.hugeicons.stroke.StopCircle
import me.rerere.hugeicons.stroke.TextSelection
import me.rerere.hugeicons.stroke.Translate
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.rikkahub.ui.hooks.rememberCopiedFlag
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalTTSState
import me.rerere.rikkahub.utils.copyMessageToClipboard
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.toLocalString
import me.rerere.rikkahub.utils.toMessageTimeString
import java.util.Locale
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppSheetItem

/** The message action icons are faint, but an icon-only control still needs 3:1 on paper (WCAG 1.4.11). */
internal const val MessageActionIconAlpha = 0.75f

@Composable
fun ColumnScope.ChatMessageActionButtons(
    message: UIMessage,
    node: MessageNode,
    onUpdate: (MessageNode) -> Unit,
    onRegenerate: () -> Unit,
    onRegenerateWithModel: ((Uuid?) -> Unit)? = null,
    onOpenActionSheet: () -> Unit,
    onTranslate: ((UIMessage, Locale) -> Unit)? = null,
    onClearTranslation: (UIMessage) -> Unit = {},
    branchEnabled: Boolean = true,
    /** The reply's stats button, shown after Read aloud (it draws nothing without usage). */
    stats: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    var showTranslateDialog by remember { mutableStateOf(false) }
    var showRegenerateConfirm by remember { mutableStateOf(false) }
    var regenModelId by remember { mutableStateOf<Uuid?>(null) }

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        val actionIconColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = MessageActionIconAlpha)

        var copied by rememberCopiedFlag()
        val copyHaptics = rememberAppHaptics()
        MessageActionBox(onClick = {
            context.copyMessageToClipboard(message)
            // The icon turns into a tick for a moment; the clipboard itself gives no feedback.
            copyHaptics.confirm()
            copied = true
        }) {
            Icon(
                imageVector = if (copied) HugeIcons.Tick02 else HugeIcons.Copy01,
                contentDescription = stringResource(if (copied) R.string.copied else R.string.copy),
                modifier = Modifier.size(16.dp),
                tint = actionIconColor
            )
        }

        MessageActionBox(
            // A tap regenerates at once (it used to always ask first); a long press opens the
            // SOTA round C dialog to run it once on a different model.
            onClick = onRegenerate,
            onLongClick = { showRegenerateConfirm = true },
        ) {
            Icon(
                imageVector = HugeIcons.Refresh03,
                contentDescription = stringResource(R.string.regenerate),
                modifier = Modifier.size(16.dp),
                tint = actionIconColor
            )
        }

        if (message.role == MessageRole.ASSISTANT) {
            val tts = LocalTTSState.current
            val settings = LocalSettings.current
            val anySpeaking by tts.isSpeaking.collectAsStateWithLifecycle()
            val speakingKey by tts.speakingKey.collectAsStateWithLifecycle()
            // Only the reply being read shows Stop (every reply used to while anything played).
            val isSpeaking = anySpeaking && speakingKey == message.id.toString()
            val isAvailable by tts.isAvailable.collectAsStateWithLifecycle()
            MessageActionBox(
                enabled = isAvailable,
                onClick = {
                    if (!isSpeaking) {
                        val text = message.toText()
                        var textToSpeak = text
                        if (settings.displaySetting.ttsOnlyReadQuoted) {
                            textToSpeak = textToSpeak.extractQuotedContentAsText() ?: textToSpeak
                        }
                        if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                            textToSpeak = textToSpeak.removeBracketedContent() ?: textToSpeak
                        }
                        tts.speakMessage(textToSpeak, message.id.toString())
                    } else {
                        tts.stop()
                    }
                }
            ) {
                Icon(
                    imageVector = if (isSpeaking) HugeIcons.StopCircle else HugeIcons.VolumeHigh,
                    contentDescription = stringResource(R.string.tts),
                    modifier = Modifier.size(16.dp),
                    tint = if (isAvailable) actionIconColor else actionIconColor.copy(alpha = 0.38f)
                )
            }

            stats?.invoke()

            // Translation button
            if (onTranslate != null) {
                MessageActionBox(onClick = { showTranslateDialog = true }) {
                    Icon(
                        imageVector = HugeIcons.Translate,
                        contentDescription = stringResource(R.string.translate),
                        modifier = Modifier.size(16.dp),
                        tint = actionIconColor
                    )
                }
            }
        }

        MessageActionBox(onClick = { onOpenActionSheet() }) {
            Icon(
                imageVector = HugeIcons.MoreVertical,
                contentDescription = stringResource(R.string.more_options),
                modifier = Modifier.size(16.dp),
                tint = actionIconColor
            )
        }

        ChatMessageBranchSelector(
            node = node,
            enabled = branchEnabled,
            onUpdate = onUpdate,
        )

        if (settings.displaySetting.showDateTimeInMessage) {
            Text(
                text = message.createdAt.toJavaLocalDateTime().toMessageTimeString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                maxLines = 1,
            )
        }
    }

    // Translation dialog
    if (showTranslateDialog && onTranslate != null) {
        LanguageSelectionDialog(
            onLanguageSelected = { language ->
                showTranslateDialog = false
                onTranslate(message, language)
            },
            onClearTranslation = {
                showTranslateDialog = false
                onClearTranslation(message)
            },
            onDismissRequest = {
                showTranslateDialog = false
            },
        )
    }

    // Regenerate confirmation dialog - SOTA round C: the model selector allows a
    // one-shot override for this regenerate only (the conversation keeps its model).
    AppConfirmDialog(
        show = showRegenerateConfirm,
        title = stringResource(R.string.regenerate_with_model),
        confirmText = stringResource(R.string.regenerate),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            showRegenerateConfirm = false
            val chosen = regenModelId
            regenModelId = null
            if (onRegenerateWithModel != null) onRegenerateWithModel(chosen) else onRegenerate()
        },
        onDismiss = {
            showRegenerateConfirm = false
            regenModelId = null
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.regenerate_confirm_message))
                Text(
                    text = stringResource(R.string.regenerate_with_model),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModelSelector(
                    modelId = regenModelId ?: settings.getCurrentChatModel()?.id,
                    providers = settings.providers,
                    type = ModelType.CHAT,
                    onSelect = { regenModelId = it.id },
                )
            }
        }
    )
}

@Composable
fun ChatMessageActionsSheet(
    message: UIMessage,
    model: Model?,
    onDelete: () -> Unit,
    onEdit: () -> Unit,
    onAskPanel: () -> Unit = {},
    onShare: () -> Unit,
    onFork: () -> Unit,
    onSelectAndCopy: () -> Unit,
    isFavorite: Boolean = false,
    onToggleFavorite: (() -> Unit)? = null,
    onWebViewPreview: () -> Unit,
    onRemember: (() -> Unit)? = null,
    onWhyDoYouKnow: (() -> Unit)? = null,
    onShowTrace: (() -> Unit)? = null,
    onDismissRequest: () -> Unit
) {
    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        // The list scrolls: with every action present, Delete was squashed off the bottom.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 8.dp)
                .padding(bottom = 16.dp),
        ) {
            AppSheetItem(
                text = stringResource(R.string.select_and_copy),
                icon = HugeIcons.TextSelection,
                onClick = {
                    onDismissRequest()
                    onSelectAndCopy()
                },
            )

            // Rooms: "What would Juno say?" - the same question, answered as another member
            // (in the menu: one more button made the action row wrap).
            val askRoster = me.rerere.rikkahub.ui.components.room.LocalRoomRoster.current
            val askActions = me.rerere.rikkahub.ui.components.room.LocalRoomActions.current
            if (
                message.role == MessageRole.ASSISTANT && askRoster != null && askActions != null &&
                me.rerere.rikkahub.room.RoomProjection.whisperFor(message, askRoster.hostId) == null
            ) {
                askRoster.members.filter { it.id != (message.speakerId ?: askRoster.hostId) }.forEach { peer ->
                    AppSheetItem(
                        text = stringResource(R.string.room_ask_as, peer.name),
                        icon = HugeIcons.UserGroup,
                        onClick = {
                            onDismissRequest()
                            askActions.askAs(message, peer.id)
                        },
                    )
                }
                // C3: talk this reply through with one or two members, in an aside of its own.
                askActions.takeAside?.let { takeAside ->
                    AppSheetItem(
                        text = stringResource(R.string.room_aside_take),
                        icon = HugeIcons.BubbleChat,
                        onClick = {
                            onDismissRequest()
                            takeAside(message)
                        },
                    )
                }
            }

            // WebView Preview (only show if message has text content)
            val hasTextContent = message.parts.filterIsInstance<UIMessagePart.Text>()
                .any { it.text.isNotBlank() }
            if (hasTextContent) {
                AppSheetItem(
                    text = stringResource(R.string.render_with_webview),
                    icon = HugeIcons.WebDesign01,
                    onClick = {
                        onDismissRequest()
                        onWebViewPreview()
                    },
                )
            }
            AppSheetItem(
                text = stringResource(R.string.edit),
                icon = HugeIcons.Edit01,
                onClick = {
                    onDismissRequest()
                    onEdit()
                },
            )

            // Ask the panel (Phase 7): this message, compared across up to three models.
            AppSheetItem(
                text = stringResource(R.string.chat_panel_action),
                icon = HugeIcons.AiBrain01,
                onClick = {
                    onDismissRequest()
                    onAskPanel()
                },
            )
            AppSheetItem(
                text = stringResource(R.string.share),
                icon = HugeIcons.Share04,
                onClick = {
                    onDismissRequest()
                    onShare()
                },
            )
            // A reply as a Clay image card: the question, the answer in the serif, the orb.
            val shareAsImage = LocalShareReplyImage.current
            if (shareAsImage != null && message.role == MessageRole.ASSISTANT && hasTextContent) {
                AppSheetItem(
                    text = stringResource(R.string.share_reply_as_image),
                    icon = HugeIcons.Image02,
                    onClick = {
                        onDismissRequest()
                        shareAsImage(message)
                    },
                )
            }
            AppSheetItem(
                text = stringResource(R.string.create_fork),
                icon = HugeIcons.GitFork,
                onClick = {
                    onDismissRequest()
                    onFork()
                },
            )
            if (onToggleFavorite != null) {
                AppSheetItem(
                    text = stringResource(
                    if (isFavorite) R.string.chat_message_remove_favorite
                    else R.string.chat_message_add_favorite
                ),
                    icon = HugeIcons.FavouriteCircle,
                    onClick = {
                        onDismissRequest()
                        onToggleFavorite()
                    },
                )
            }

            // SOTA round - memory actions: remember a message into memory, or explain the
            // recall of a turn ("why do you know that?" opens the recall sheet).
            if (onRemember != null) {
                AppSheetItem(
                    text = stringResource(R.string.memory_remember_action),
                    icon = HugeIcons.AiBrain01,
                    onClick = {
                        onDismissRequest()
                        onRemember()
                    },
                )
            }
            if (onShowTrace != null) {
                AppSheetItem(
                    text = stringResource(R.string.chat_trace_title),
                    icon = HugeIcons.InformationCircle,
                    onClick = {
                        onDismissRequest()
                        onShowTrace()
                    },
                )
            }
            if (onWhyDoYouKnow != null) {
                AppSheetItem(
                    text = stringResource(R.string.memory_why_action),
                    icon = HugeIcons.Idea01,
                    onClick = {
                        onDismissRequest()
                        onWhyDoYouKnow()
                    },
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            AppSheetItem(
                text = stringResource(R.string.delete),
                icon = HugeIcons.Delete01,
                onClick = {
                    onDismissRequest()
                    onDelete()
                },
                destructive = true,
            )

            // Message Info
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                ProvideTextStyle(MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)) {
                    Text(message.createdAt.toJavaLocalDateTime().toLocalString())
                    if (model != null) {
                        Text(me.rerere.rikkahub.ui.components.message.tools.prettyModelName(model.displayName, model.modelId))
                    }
                }
            }
        }
    }
}

/**
 * Phase 10 D3 - a 48dp touch target around a 18dp message-action icon. The old
 * shape (16dp icon + 8dp padding = 32dp) was below the minimum touch target
 * guidance, so the actions were hard to hit.
 */
@Composable
private fun MessageActionBox(
    onClick: () -> Unit,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .pressScale(interaction)
            .clip(CircleShape)
            .combinedClickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = LocalIndication.current,
                onLongClick = onLongClick,
                onClick = onClick,
            )
            .size(48.dp),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
