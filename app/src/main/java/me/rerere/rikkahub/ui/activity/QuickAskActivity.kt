package me.rerere.rikkahub.ui.activity

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.LinkSquare02
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ACTION_QUICK_ASK
import me.rerere.rikkahub.ACTION_VOICE
import me.rerere.rikkahub.EXTRA_QUICK_ASK_PREFILL
import me.rerere.rikkahub.EXTRA_QUICK_ASK_TEXT
import me.rerere.rikkahub.QuickActionHandoff
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.ui.components.RestoreGate
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.theme.AxonTheme

/**
 * Wire-up round - quick-ask dialog: a small floating text box (home widget "Ask" button,
 * quick-ask entry points) that hands the typed text to the existing share-handler pipeline
 * (pick assistant -> chat). Not exported; launched only from our own PendingIntents.
 */
class QuickAskActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Quick-ask can display private chat content in an
        // overlay above other apps; shield it from screenshots/recents like the main route.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        val replyTo = intent.getStringExtra(EXTRA_REPLY_CONVERSATION_ID)
            ?.let { runCatching { kotlin.uuid.Uuid.parse(it) }.getOrNull() }
        setContent {
            AxonTheme {
                // Opened from the floating reply bubble: that chat's reply, and a box to answer it.
                if (replyTo != null) {
                    // The reply reads the chat database: wait for a staged restore or the
                    // pre-update copy to finish instead of opening it on the main thread.
                    RestoreGate { ReplyFromBubble(conversationId = replyTo, onClose = { finish() }) }
                    return@AxonTheme
                }
                QuickAskDialog(
                    onSend = { text -> send(text) },
                    // External RUN_CHAT opens this dialog pre-filled.
                    initialText = intent.getStringExtra(EXTRA_QUICK_ASK_PREFILL).orEmpty(),
                    onVoice = {
                        startActivity(
                            Intent(this, RouteActivity::class.java).apply {
                                action = ACTION_VOICE
                                // Own-process trust marker.
                                putExtra(QuickActionHandoff.EXTRA_NONCE, QuickActionHandoff.arm(ACTION_VOICE))
                            }
                        )
                        finish()
                    },
                )
            }
        }
    }

    private fun send(text: String) {
        if (text.isNotBlank()) {
            startActivity(
                Intent(this, RouteActivity::class.java).apply {
                    action = ACTION_QUICK_ASK
                    putExtra(EXTRA_QUICK_ASK_TEXT, text)
                    // Own-process trust marker.
                    putExtra(QuickActionHandoff.EXTRA_NONCE, QuickActionHandoff.arm(ACTION_QUICK_ASK))
                }
            )
        }
        finish()
    }
}

@Composable
private fun QuickAskDialog(
    onSend: (String) -> Unit,
    onVoice: () -> Unit,
    initialText: String = "",
) {
    var text by rememberSaveable { mutableStateOf(initialText) }
    val settings by org.koin.compose.koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>()
        .settingsFlow.collectAsStateWithLifecycle()
    // Nothing was focused: the dialog opened without the keyboard and the
    // user had to tap the field first.
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }
    Box(modifier = Modifier.padding(16.dp)) {
        AssistSurface(shape = RoundedCornerShape(28.dp)) {
            Column(
                modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AxonOrb(state = OrbState.IDLE, size = 34.dp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(R.string.quick_ask_title), style = MaterialTheme.typography.titleMedium)
                        // Who will answer: the assistant and its model.
                        val who = listOfNotNull(
                            settings.getCurrentAssistant().name.takeIf { it.isNotBlank() },
                            settings.getCurrentChatModel()?.let { me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId) }?.takeIf { it.isNotBlank() },
                        ).joinToString(", ")
                        if (who.isNotEmpty()) {
                            Text(
                                text = who,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                QuickComposer(
                    text = text,
                    onText = { text = it },
                    hint = stringResource(R.string.quick_ask_hint),
                    onSend = { if (text.isNotBlank()) onSend(text) },
                    modifier = Modifier.focusRequester(focusRequester),
                    leading = {
                        IconButton(onClick = onVoice) {
                            Icon(
                                HugeIcons.Mic01,
                                contentDescription = stringResource(R.string.quick_ask_voice),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }
        }
    }
}

/** Extra: the chat whose reply the floating bubble opened. */
const val EXTRA_REPLY_CONVERSATION_ID = "me.rerere.rikkahub.extra.REPLY_CONVERSATION_ID"

/** The ask box of the floating sheets: the field, then a clay send disc. */
@Composable
private fun QuickComposer(
    text: String,
    onText: (String) -> Unit,
    hint: String,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
) {
    androidx.compose.material3.Surface(
        shape = RoundedCornerShape(22.dp),
        color = assistField(),
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
            leading?.invoke()
            androidx.compose.material3.TextField(
                value = text,
                onValueChange = onText,
                modifier = Modifier
                    .weight(1f)
                    .then(modifier),
                placeholder = { Text(hint, maxLines = 1) },
                textStyle = MaterialTheme.typography.bodyLarge,
                maxLines = 4,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    imeAction = androidx.compose.ui.text.input.ImeAction.Send,
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSend = { onSend() }),
                colors = androidx.compose.material3.TextFieldDefaults.colors(
                    focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    disabledContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    disabledIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    cursorColor = AXON_CLAY,
                ),
            )
            AssistSendButton(enabled = text.isNotBlank(), onClick = onSend)
        }
    }
}

@Composable
private fun ReplyFromBubble(conversationId: kotlin.uuid.Uuid, onClose: () -> Unit) {
    val chatService: me.rerere.rikkahub.service.ChatService = org.koin.compose.koinInject()
    val settingsStore: me.rerere.rikkahub.data.datastore.SettingsStore = org.koin.compose.koinInject()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val conversation by remember(conversationId) { chatService.getConversationFlow(conversationId) }
        .collectAsState()
    val job by remember(conversationId) { chatService.getGenerationJobStateFlow(conversationId) }
        .collectAsState(initial = null)
    val lastReply = conversation.currentMessages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
    val reply = lastReply?.toText().orEmpty()
    val state = when {
        job != null -> me.rerere.rikkahub.service.bubble.BubbleState.WRITING
        else -> me.rerere.rikkahub.service.bubble.endedState(lastReply)
    }
    var text by rememberSaveable { mutableStateOf("") }
    val scroll = androidx.compose.foundation.rememberScrollState()
    // The newest words stay in view while the reply writes.
    LaunchedEffect(reply.length) { scroll.scrollTo(scroll.maxValue) }
    val send = {
        val sent = me.rerere.rikkahub.service.bubble.sendQuickReply(conversationId, text) { id, parts ->
            chatService.sendMessage(id, parts, ownerTyped = true)
        }
        if (sent) onClose()
    }
    // The reply renders with the chat's own Markdown, which reads the settings.
    androidx.compose.runtime.CompositionLocalProvider(me.rerere.rikkahub.ui.context.LocalSettings provides settings) {
        me.rerere.rikkahub.ui.context.OverlayChatLocals {
        Box(modifier = Modifier.padding(16.dp)) {
            AssistSurface(shape = RoundedCornerShape(28.dp)) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AxonOrb(state = state.toOrbState(), size = 34.dp)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = conversation.title.ifBlank { stringResource(R.string.reply_bubble_title) },
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            Text(
                                text = stringResource(
                                    when (state) {
                                        me.rerere.rikkahub.service.bubble.BubbleState.WRITING -> R.string.reply_bubble_writing
                                        me.rerere.rikkahub.service.bubble.BubbleState.NEEDS_YOU -> R.string.reply_bubble_needs_you
                                        me.rerere.rikkahub.service.bubble.BubbleState.FAILED -> R.string.reply_bubble_failed
                                        me.rerere.rikkahub.service.bubble.BubbleState.DONE -> R.string.reply_bubble_done
                                    },
                                ),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = {
                            runCatching { chatService.conversationPendingIntent(conversationId).send() }
                                .onFailure { android.util.Log.w("QuickAsk", "open chat failed", it) }
                            onClose()
                        }) {
                            Icon(
                                HugeIcons.LinkSquare02,
                                contentDescription = stringResource(R.string.reply_bubble_open),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(scroll),
                    ) {
                        if (reply.isBlank()) {
                            Text("…", style = MaterialTheme.typography.bodyMedium)
                        } else {
                            me.rerere.rikkahub.ui.components.richtext.MarkdownBlock(
                                content = reply,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    QuickComposer(
                        text = text,
                        onText = { text = it },
                        hint = stringResource(R.string.reply_bubble_hint),
                        onSend = { send() },
                    )
                }
            }
        }
        }
    }
}

private fun me.rerere.rikkahub.service.bubble.BubbleState.toOrbState(): OrbState = when (this) {
    me.rerere.rikkahub.service.bubble.BubbleState.WRITING -> OrbState.WORKING
    me.rerere.rikkahub.service.bubble.BubbleState.NEEDS_YOU -> OrbState.NEEDS_YOU
    me.rerere.rikkahub.service.bubble.BubbleState.FAILED -> OrbState.FAILED
    me.rerere.rikkahub.service.bubble.BubbleState.DONE -> OrbState.DONE
}
