package me.rerere.rikkahub.ui.pages.chat

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Conversation
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton

// 消息节点数量警告阈值
const val MESSAGE_NODE_WARNING_THRESHOLD = 768
const val LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD = 300_000

data class ConversationSizeInfo(
    val nodeCount: Int,
    val lastAssistantInputTokens: Int,
    val exceedNodeCountThreshold: Boolean,
    val exceedInputTokenThreshold: Boolean,
    val showWarning: Boolean
)

/**
 * The memo key was `size + lastId`, but the assistant's usage lands
 * on the SAME node after the turn completes: count and id both unchanged, so the memo returned the
 * pre-usage snapshot and the size warning could never fire for the turn that pushed the
 * conversation past the threshold - only one turn later, when a new node moved the count.
 *
 * The token figure is part of the key now, and the computation is a pure function so it can be
 * tested without composition.
 */
internal fun lastAssistantInputTokens(conversation: Conversation): Int {
    // Index walk from the end: asReversed() + map() allocated a
    // reversed view and a copy of every node's message wrapper before firstOrNull short-circuited,
    // and the chat top bar calls this at stream cadence.
    val nodes = conversation.messageNodes
    for (index in nodes.indices.reversed()) {
        val message = nodes[index].currentMessage
        // The last request's prompt is the context size; a multi-step turn's promptTokens is
        // the sum of all its requests.
        if (message.role == MessageRole.ASSISTANT) {
            val usage = message.usage ?: return 0
            return usage.lastRequestPromptTokens.takeIf { it > 0 } ?: usage.promptTokens
        }
    }
    return 0
}

/**
 * What the chat's cost depends on: every message's usage and model. Read at stream cadence, so
 * it walks without allocating; streamed text alone leaves it unchanged.
 */
internal fun chatCostKey(conversation: Conversation): Long {
    var key = 0L
    var count = 0
    for (node in conversation.messageNodes) {
        for (message in node.messages) {
            count++
            key = key * 31 + (message.usage?.hashCode() ?: 0) * 17L + (message.modelId?.hashCode() ?: 0)
        }
    }
    return key * 31 + count
}

internal fun conversationSizeInfo(
    conversation: Conversation,
    contextWindow: Int? = null,
): ConversationSizeInfo {
    val nodeCount = conversation.messageNodes.size
    val lastAssistantInputTokens = lastAssistantInputTokens(conversation)
    val exceedNodeCountThreshold = nodeCount > MESSAGE_NODE_WARNING_THRESHOLD
    // SOTA round C - window-relative: warn at 90% of the model's resolved context
    // window; the legacy absolute threshold applies only when the window is unknown.
    // (The old shape AND-gated this behind the node count, which made it dead on
    // every modern window.)
    val exceedInputTokenThreshold = ContextUsage.exceedsWindowThreshold(
        tokens = lastAssistantInputTokens,
        windowTokens = contextWindow,
        legacyThreshold = LAST_ASSISTANT_INPUT_TOKEN_WARNING_THRESHOLD,
    )
    return ConversationSizeInfo(
        nodeCount = nodeCount,
        lastAssistantInputTokens = lastAssistantInputTokens,
        exceedNodeCountThreshold = exceedNodeCountThreshold,
        exceedInputTokenThreshold = exceedInputTokenThreshold,
        showWarning = exceedNodeCountThreshold || exceedInputTokenThreshold
    )
}

/** The warning fired because the last reply's context is near the model's limit (it says so, not the message count). */
internal fun sizeWarningIsTokens(info: ConversationSizeInfo): Boolean = info.exceedInputTokenThreshold

/** The long-chat dialog's token figure, as [locale] writes a number: "180,000", and "180 000" in Russian (not a decimal). */
internal fun sizeWarningTokens(tokens: Int, locale: java.util.Locale): String =
    java.text.NumberFormat.getIntegerInstance(locale).format(tokens.toLong())

@Composable
fun rememberConversationSizeInfo(
    conversation: Conversation,
    contextWindow: Int? = null,
): ConversationSizeInfo {
    // Key by node count + last node's id (cheap; avoids list-reference comparison) AND the last
    // assistant turn's token count, which is written onto an existing node after the turn ends.
    val nodesKey = buildString {
        append(conversation.messageNodes.size)
        append('|')
        append(conversation.messageNodes.lastOrNull()?.id?.toString() ?: "")
        append('|')
        append(lastAssistantInputTokens(conversation))
    }
    return remember(nodesKey, contextWindow) { conversationSizeInfo(conversation, contextWindow) }
}

/** Chats already warned about in this app session: the warning shows once per chat per session. */
internal object LongChatWarnings {
    private val shown = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<kotlin.uuid.Uuid, Boolean>())
    fun shouldShow(conversationId: kotlin.uuid.Uuid): Boolean = conversationId !in shown
    fun markShown(conversationId: kotlin.uuid.Uuid) {
        shown += conversationId
    }
}

@Composable
fun ConversationSizeWarningDialog(
    sizeInfo: ConversationSizeInfo,
    onDismiss: () -> Unit,
    /** Shrinks the chat now; null hides the button. */
    onShrink: (() -> Unit)? = null,
) {
    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = HugeIcons.Alert01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
        },
        title = {
            Text(text = stringResource(R.string.chat_size_dialog_title))
        },
        text = {
            val locale = LocalResources.current.configuration.locales[0]
            val content = if (sizeWarningIsTokens(sizeInfo)) {
                stringResource(R.string.chat_size_dialog_content_tokens, sizeWarningTokens(sizeInfo.lastAssistantInputTokens, locale))
            } else {
                stringResource(R.string.chat_size_dialog_content, sizeInfo.nodeCount)
            }
            Text(text = content)
        },
        confirmButton = {
            if (onShrink != null) {
                AppPrimaryButton(onClick = {
                    onShrink()
                    onDismiss()
                }) {
                    Text(stringResource(R.string.chat_size_dialog_shrink))
                }
            } else {
                AppPrimaryButton(onClick = onDismiss) {
                    Text(stringResource(R.string.confirm))
                }
            }
        },
        dismissButton = if (onShrink != null) {
            {
                me.rerere.rikkahub.ui.components.ui.AppQuietButton(onClick = onDismiss) {
                    Text(stringResource(R.string.chat_size_dialog_later))
                }
            }
        } else {
            null
        },
    )
}
