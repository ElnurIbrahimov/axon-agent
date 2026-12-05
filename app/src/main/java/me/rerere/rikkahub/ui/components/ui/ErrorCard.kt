package me.rerere.rikkahub.ui.components.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.platform.testTag
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatErrorKind
import me.rerere.rikkahub.service.ChatErrorSolution
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.modifier.softShadow
import kotlin.uuid.Uuid

/** What the error card can do about a failure; null hides that button. */
data class ChatErrorActions(
    val onRetry: ((ChatError) -> Unit)? = null,
    val onSwitchModel: ((ChatError) -> Unit)? = null,
    val onShrinkAndRetry: ((ChatError) -> Unit)? = null,
)

/**
 * U8b - a reply that failed says so in the chat, under the reply, not in a card floating over the
 * composer; other failures (an action, a warning) keep the floating card. First: the reply errors.
 */
fun splitReplyErrors(errors: List<ChatError>): Pair<List<ChatError>, List<ChatError>> =
    errors.partition { it.origin == me.rerere.rikkahub.service.ChatErrorOrigin.REPLY }

/** The chat screen provides its actions here; other screens show the card without buttons. */
val LocalChatErrorActions = staticCompositionLocalOf { ChatErrorActions() }

/** A reply's failure, shown in the chat under the reply, takes the quiet card. */
internal fun isQuietErrorCard(error: ChatError): Boolean =
    error.origin == me.rerere.rikkahub.service.ChatErrorOrigin.REPLY

/**
 * The quiet card for a failed reply: the card surface with a hairline tinted by the error colour,
 * a small warning sign, the plain sentence, then Retry as the one filled button and Switch model
 * and Details as quiet words.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun QuietReplyErrorCard(
    error: ChatError,
    plain: Int?,
    actions: ChatErrorActions,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboard.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val muted = colors.onSurfaceVariant
    var showDetails by remember(error.id) { mutableStateOf(false) }
    val raw = error.error.message ?: "Unknown error"
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("error_card_quiet"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.appSurfaces.card,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.error.copy(alpha = 0.4f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = HugeIcons.Alert02,
                    contentDescription = null,
                    tint = colors.error,
                    modifier = Modifier
                        .padding(top = 14.dp)
                        .size(16.dp),
                )
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 10.dp, top = 12.dp, end = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (error.title != null) {
                        Text(
                            text = error.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = if (plain != null) stringResource(plain) else raw,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                    )
                    if (plain != null && showDetails) {
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            Text(
                                text = raw,
                                style = MaterialTheme.typography.bodySmall,
                                color = muted,
                                modifier = Modifier
                                    .heightIn(max = 160.dp)
                                    .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                            )
                        }
                    }
                    if (error.solution == ChatErrorSolution.CheckFastModelSettings) {
                        val linkColor = colors.primary
                        val checkLabel = stringResource(R.string.chat_page_check_fast_model_settings)
                        Text(
                            text = buildAnnotatedString {
                                withLink(
                                    LinkAnnotation.Clickable(
                                        tag = "check_fast_model_settings",
                                        styles = TextLinkStyles(
                                            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                                        ),
                                        linkInteractionListener = { navController.navigate(Screen.SettingModels) },
                                    )
                                ) {
                                    append(checkLabel)
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(
                                ClipEntry(
                                    clipData = ClipData.newPlainText(
                                        "Error",
                                        buildString {
                                            error.title?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                                            append(raw)
                                        },
                                    )
                                )
                            )
                        }
                    },
                ) {
                    Icon(
                        imageVector = HugeIcons.Copy01,
                        contentDescription = stringResource(R.string.accessibility_copy_error_message),
                        tint = muted,
                        modifier = Modifier.size(18.dp),
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.chat_page_dismiss_error),
                        tint = muted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            val forReply = error.conversationId != null
            val retry = actions.onRetry.takeIf { forReply }
            val switchModel = actions.onSwitchModel.takeIf {
                forReply && error.kind != ChatErrorKind.CONTEXT_LIMIT && error.kind != ChatErrorKind.BLOCKED
            }
            val shrink = actions.onShrinkAndRetry.takeIf { forReply && error.kind == ChatErrorKind.CONTEXT_LIMIT }
            if (retry != null || switchModel != null || shrink != null || plain != null) {
                androidx.compose.foundation.layout.FlowRow(
                    // Under the sentence, not under the warning sign.
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 26.dp, top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    if (shrink != null) {
                        AppPrimaryButton(onClick = { shrink(error) }) {
                            Text(stringResource(R.string.chat_error_shrink_retry))
                        }
                    } else if (retry != null) {
                        AppPrimaryButton(onClick = { retry(error) }) {
                            Text(stringResource(R.string.chat_error_retry))
                        }
                    }
                    if (switchModel != null) {
                        AppQuietButton(onClick = { switchModel(error) }) {
                            Text(stringResource(R.string.chat_error_switch_model))
                        }
                    }
                    if (plain != null) {
                        AppQuietButton(onClick = { showDetails = !showDetails }) {
                            Text(stringResource(if (showDetails) R.string.chat_error_hide_details else R.string.chat_error_details))
                        }
                    }
                }
            }
        }
    }
}

/** One plain sentence for a failure kind; null for a failure with no better words than its own. */
private fun plainErrorRes(kind: ChatErrorKind): Int? = when (kind) {
    ChatErrorKind.AUTH -> R.string.chat_error_auth
    ChatErrorKind.PAYMENT -> R.string.chat_error_payment
    ChatErrorKind.RATE_LIMIT -> R.string.chat_error_rate_limit
    ChatErrorKind.SERVER -> R.string.chat_error_server
    ChatErrorKind.TIMEOUT -> R.string.chat_error_timeout
    ChatErrorKind.CONTEXT_LIMIT -> R.string.chat_error_context_limit
    ChatErrorKind.NETWORK -> R.string.chat_error_network
    ChatErrorKind.BLOCKED -> R.string.chat_error_blocked
    ChatErrorKind.OTHER -> null
}

@Composable
fun ErrorCardsDisplay(
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = errors.isNotEmpty(),
        modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End,
        ) {
            // 清除全部按钮（当有多个错误时显示）
            if (errors.size > 1) {
                Surface(
                    onClick = onClearAllErrors,
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.8f),
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = HugeIcons.Delete01,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = stringResource(R.string.chat_page_clear_all_errors),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // 错误卡片列表
            errors.forEach { error ->
                ErrorCard(
                    error = error,
                    onDismiss = { onDismissError(error.id) },
                )
            }
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun ErrorCard(
    error: ChatError,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboard.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()
    val checkFastModelSettings = stringResource(R.string.chat_page_check_fast_model_settings)
    val linkColor = MaterialTheme.colorScheme.primary
    val actions = LocalChatErrorActions.current
    val notice = error.origin == me.rerere.rikkahub.service.ChatErrorOrigin.WARNING
    val plain = plainErrorRes(error.kind)
    val cardColor = if (notice) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer
    val onCardColor = if (notice) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onErrorContainer
    var showDetails by remember(error.id) { mutableStateOf(false) }
    val raw = error.error.message ?: "Unknown error"

    // Only conversation-less noise auto-dismisses after 5 s; an error
    // attached to a conversation (the only ones this surface shows now) is terminal for
    // the user's turn and stays until dismissed.
    LaunchedEffect(error.id) {
        if (error.conversationId == null) {
            delay(5000)
            onDismiss()
        }
    }

    // A failed reply sits under the calm serif text it interrupted, so it is quiet: the card
    // surface, a hairline tinted with the error colour and one small warning sign, not a solid
    // dark-red slab. The floating cards (actions, warnings) keep their container.
    if (isQuietErrorCard(error)) {
        QuietReplyErrorCard(error = error, plain = plain, actions = actions, onDismiss = onDismiss, modifier = modifier)
        return
    }

    Surface(
        modifier = modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large),
        shape = MaterialTheme.shapes.large,
        color = cardColor,
        contentColor = onCardColor,
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (error.title != null) {
                    Text(
                        text = error.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = onCardColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    // A known kind reads as one plain sentence; the provider's own text waits
                    // behind Details.
                    text = if (plain != null) stringResource(plain) else raw,
                    style = MaterialTheme.typography.bodySmall,
                    color = onCardColor.copy(alpha = 0.8f),
                    overflow = TextOverflow.Ellipsis,
                )
                if (plain != null && showDetails) {
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        // A provider's raw error can be pages long: it scrolls inside the card.
                        Text(
                            text = raw,
                            style = MaterialTheme.typography.bodySmall,
                            color = onCardColor.copy(alpha = 0.7f),
                            modifier = Modifier
                                .heightIn(max = 160.dp)
                                .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                        )
                    }
                }
                if (error.solution == ChatErrorSolution.CheckFastModelSettings) {
                    Text(
                        text = buildAnnotatedString {
                            withLink(
                                LinkAnnotation.Clickable(
                                    tag = "check_fast_model_settings",
                                    styles = TextLinkStyles(
                                        style = SpanStyle(
                                            color = linkColor,
                                            textDecoration = TextDecoration.Underline,
                                        )
                                    ),
                                    linkInteractionListener = {
                                        navController.navigate(Screen.SettingModels)
                                    },
                                )
                            ) {
                                append(checkFastModelSettings)
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            IconButton(
                onClick = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(
                                // The title carries the "tried: A -> B"
                                // failover trail; a copied report must include it.
                                clipData = ClipData.newPlainText(
                                    "Error",
                                    buildString {
                                        error.title?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                                        append(error.error.message ?: "Unknown error")
                                    },
                                )
                            )
                        )
                    }
                },
                modifier = Modifier.minimumInteractiveComponentSize().size(32.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Copy01,
                    contentDescription = stringResource(R.string.accessibility_copy_error_message),
                    tint = onCardColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.minimumInteractiveComponentSize().size(32.dp),
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.chat_page_dismiss_error),
                    tint = onCardColor,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        // Retrying or switching model only helps when a reply failed, not a translation, an
        // approval or a notice.
        val forReply = error.conversationId != null && error.origin == me.rerere.rikkahub.service.ChatErrorOrigin.REPLY
        val retry = actions.onRetry.takeIf { forReply }
        val switchModel = actions.onSwitchModel.takeIf {
            forReply && error.kind != ChatErrorKind.CONTEXT_LIMIT && error.kind != ChatErrorKind.BLOCKED
        }
        val shrink = actions.onShrinkAndRetry.takeIf { forReply && error.kind == ChatErrorKind.CONTEXT_LIMIT }
        if (retry != null || switchModel != null || shrink != null || plain != null) {
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                val onCard = onCardColor
                if (shrink != null) {
                    AppQuietButton(onClick = { shrink(error) }, contentColor = onCard) {
                        Text(stringResource(R.string.chat_error_shrink_retry))
                    }
                } else if (retry != null) {
                    AppQuietButton(onClick = { retry(error) }, contentColor = onCard) {
                        Text(stringResource(R.string.chat_error_retry))
                    }
                }
                if (switchModel != null) {
                    AppQuietButton(onClick = { switchModel(error) }, contentColor = onCard) {
                        Text(stringResource(R.string.chat_error_switch_model))
                    }
                }
                if (plain != null) {
                    AppQuietButton(onClick = { showDetails = !showDetails }, contentColor = onCard) {
                        Text(stringResource(if (showDetails) R.string.chat_error_hide_details else R.string.chat_error_details))
                    }
                }
            }
        }
        }
    }
}
