package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalSettings
import kotlin.uuid.Uuid

/**
 * A reply names its model only when it differs from the reply before it: the header already
 * names the current one, so the first reply of a chat says nothing.
 */
internal fun modelChangeVisible(previousModelId: Uuid?, modelId: Uuid?): Boolean =
    previousModelId != null && modelId != null && previousModelId != modelId

/**
 * Whether a message gets a line above it: only what the owner switched on (the avatar, the model
 * header), or a reply from a newly picked model. Not a member's reply in a room: the room's run
 * row names its speaker beside the gutter (RoomRunRow), whatever these settings say.
 */
internal fun messageHeaderVisible(
    role: MessageRole,
    inRoom: Boolean,
    showUserAvatar: Boolean,
    showModelIcon: Boolean,
    showModelName: Boolean,
    modelChanged: Boolean,
): Boolean = when (role) {
    MessageRole.USER -> showUserAvatar
    MessageRole.ASSISTANT -> !inRoom && (showModelIcon || showModelName || modelChanged)
    else -> false
}

@Composable
fun ChatMessageUserAvatar(
    message: UIMessage,
    avatar: Avatar,
    nickname: String,
    modifier: Modifier = Modifier,
) {
    val settings = LocalSettings.current
    if (message.role == MessageRole.USER && !message.parts.isEmptyUIMessage() && settings.displaySetting.showUserAvatar) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // No name above your own messages; the avatar (when shown) is enough.
            AvatarRing {
                UIAvatar(
                    name = nickname,
                    modifier = Modifier.size(CHAT_AVATAR_SIZE),
                    value = avatar,
                    loading = false,
                )
            }
        }
    }
}

@Composable
fun ChatMessageAssistantAvatar(
    message: UIMessage,
    loading: Boolean,
    model: Model?,
    assistant: Assistant?,
    modifier: Modifier = Modifier,
    /** The model differs from the previous reply's: with the header off, one quiet line names it. */
    modelChanged: Boolean = false,
) {
    val settings = LocalSettings.current
    val showIcon = settings.displaySetting.showModelIcon
    val showName = settings.displaySetting.showModelName
    if (message.role != MessageRole.ASSISTANT) return
    if (!showIcon && !showName) {
        if (modelChanged && model != null) ModelChangeLine(name = prettyModelName(model.displayName, model.modelId), modifier = modifier)
        return
    }
    val useAssistantAvatar = assistant?.useAssistantAvatar == true
    if (model != null || useAssistantAvatar) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
        ) {
            if (useAssistantAvatar) {
                if (showIcon) {
                    AvatarRing {
                        UIAvatar(
                            name = assistant.name,
                            modifier = Modifier.size(CHAT_AVATAR_SIZE),
                            value = assistant.avatar,
                            loading = loading,
                        )
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showName) {
                        Text(
                            text = assistant.name.ifEmpty { stringResource(R.string.assistant_page_default_assistant) },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // The assistant's picture does not say which model wrote the reply.
                    if (modelChanged && model != null) {
                        ModelChangeLine(name = prettyModelName(model.displayName, model.modelId))
                    }
                }
            } else if (model != null) {
                if (showIcon) {
                    AvatarRing {
                        AutoAIIcon(
                            name = model.modelId,
                            modifier = Modifier.size(CHAT_AVATAR_SIZE),
                            loading = loading
                        )
                    }
                }
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // With the name off, a logo alone does not say a newly picked model wrote this.
                    if (showName || modelChanged) {
                        Text(
                            text = prettyModelName(model.displayName, model.modelId),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private val CHAT_AVATAR_SIZE = 28.dp
private val CHAT_AVATAR_RING_WIDTH = 1.5.dp
private val CHAT_AVATAR_RING_GAP = 2.dp

/** A face above a message: the picture inside a thin accent ring, with a sliver of paper between. */
@Composable
private fun AvatarRing(content: @Composable () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(CHAT_AVATAR_SIZE + (CHAT_AVATAR_RING_WIDTH + CHAT_AVATAR_RING_GAP) * 2)
            .border(CHAT_AVATAR_RING_WIDTH, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f), CircleShape),
    ) {
        content()
    }
}

/** "· Claude Opus 5.5": a small dot and the new model's name, in the quiet label grey. */
@Composable
private fun ModelChangeLine(name: String, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(4.dp)
                .clip(CircleShape)
                .background(ink.copy(alpha = 0.6f)),
        )
        Text(
            text = name,
            style = MaterialTheme.typography.labelMedium,
            color = ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
