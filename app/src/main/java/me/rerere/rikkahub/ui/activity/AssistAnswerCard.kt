package me.rerere.rikkahub.ui.activity

import android.content.Intent
import android.util.Log
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.LinkSquare02
import me.rerere.hugeicons.stroke.TextCreation
import me.rerere.rikkahub.R
import me.rerere.rikkahub.assist.AssistContext
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton

private const val TAG = "AxonAssist"

/**
 * The floating assistant's answer card: the captured screen when the owner asked to see it, the
 * working line, a paused queue, the last error, the answer as it is written, a call waiting for
 * the owner's yes, and the answer's actions. [screen] is the panel's already-guarded screen
 * context (null on the lock screen); [approvalCard] draws a waiting call the panel answers itself.
 */
@Composable
internal fun AssistAnswerCard(
    turn: AssistTurn,
    screen: AssistContext?,
    showPreview: Boolean,
    pacedAnswer: String,
    answerBody: @Composable (String) -> Unit,
    answerMax: Dp,
    conversationId: String?,
    fromKeyguard: Boolean,
    onResumeQueue: () -> Unit,
    onDismissError: (ChatError) -> Unit,
    onStop: () -> Unit,
    onInsert: (String) -> Unit,
    onNewQuestion: () -> Unit,
    onOpenChat: (String) -> Unit,
    approvalCard: @Composable (UIMessagePart.Tool) -> Unit,
) {
    val ctx = screen
    val processingStatus = turn.processingStatus
    val queuePaused = turn.queuePaused
    val visibleError = turn.visibleError
    val answerText = turn.answerText
    val answerFinished = turn.answerFinished
    val generating = turn.generating
    val pendingTool = turn.pendingTool
    AssistSurface(shape = RoundedCornerShape(24.dp)) {
        Column(
            modifier = Modifier
                .animateContentSize()
                .padding(start = 16.dp, end = 10.dp, top = 14.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (showPreview && ctx != null) {
                ctx.screenshot?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = stringResource(R.string.assist_screenshot_alt),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .clip(RoundedCornerShape(14.dp)),
                        contentScale = ContentScale.Fit,
                    )
                }
                if (ctx.screenTexts.isNotEmpty()) {
                    Surface(color = assistField(), shape = RoundedCornerShape(14.dp)) {
                        Text(
                            text = ctx.screenTexts.joinToString("\n"),
                            modifier = Modifier
                                .padding(10.dp)
                                .heightIn(max = 160.dp)
                                .verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            processingStatus?.let { status ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    me.rerere.rikkahub.ui.overlay.AxonOrb(
                        state = me.rerere.rikkahub.ui.overlay.OrbState.WORKING,
                        size = 18.dp,
                    )
                    Text(text = status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            if (queuePaused) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.chat_page_voice_resume_queue),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    AppQuietButton(onClick = onResumeQueue) {
                        Text(stringResource(R.string.chat_page_queue_resume))
                    }
                }
            }

            visibleError?.let { error ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(
                            text = error.title ?: error.error.message ?: stringResource(R.string.assist_error_generic),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier
                                .heightIn(max = 120.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            AppQuietButton(
                                onClick = { onDismissError(error) },
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ) {
                                Text(stringResource(R.string.chat_page_dismiss_error))
                            }
                        }
                    }
                }
            }

            if (answerText.isNotEmpty()) {
                val answerScroll = rememberScrollState()
                // Stays on the newest words while the answer is written, including the
                // last words the pacer reveals after the stream ends.
                val writing by androidx.compose.runtime.rememberUpdatedState(
                    generating || pacedAnswer.length < answerText.length,
                )
                LaunchedEffect(answerScroll) {
                    androidx.compose.runtime.snapshotFlow { answerScroll.maxValue }
                        .collect { if (writing) answerScroll.scrollTo(it) }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 6.dp)
                        .heightIn(max = answerMax)
                        .verticalScroll(answerScroll),
                ) {
                    // Selectable once written; the same rendered text moves in.
                    if (answerFinished && !generating) {
                        androidx.compose.foundation.text.selection.SelectionContainer { answerBody(pacedAnswer) }
                    } else {
                        answerBody(pacedAnswer)
                    }
                }
            }

            pendingTool?.takeIf { it.toolName in ASSIST_CHAT_ONLY_TOOLS }?.let {
                // A question or a job to set up needs the full chat card.
                val openId = conversationId
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.assist_answer_in_chat),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (openId != null) {
                        AppQuietButton(onClick = { onOpenChat(openId) }) {
                            Text(stringResource(R.string.assist_open_in_chat))
                        }
                    }
                }
            }
            pendingTool?.takeIf { it.toolName !in ASSIST_CHAT_ONLY_TOOLS }?.let { tool -> approvalCard(tool) }

            val openId = conversationId
            if (openId != null) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (generating) {
                        // Stop while it writes.
                        val stopLabel = stringResource(R.string.stop)
                        IconButton(onClick = onStop) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(MaterialTheme.colorScheme.onSurface)
                                    .semantics { contentDescription = stopLabel },
                            )
                        }
                    } else if (answerText.isNotEmpty()) {
                        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                        AssistAction(HugeIcons.Copy01, stringResource(R.string.copy)) {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(answerText))
                        }
                        // Types the answer into the text field of the app behind the panel.
                        if (!fromKeyguard) {
                            AssistAction(HugeIcons.TextCreation, stringResource(R.string.assist_insert)) {
                                onInsert(answerText)
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onNewQuestion) {
                        Icon(
                            HugeIcons.Add01,
                            contentDescription = stringResource(R.string.assist_new_question),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (answerText.isNotEmpty()) {
                        AssistAction(HugeIcons.LinkSquare02, stringResource(R.string.assist_open_in_chat)) {
                            onOpenChat(openId)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Shown instead of shrinking when there is no overlay permission for the bubble: Allow opens the
 * system screen for it, Close leaves the panel.
 */
@Composable
internal fun AssistOverlayPermissionCard(onClose: () -> Unit) {
    val context = LocalContext.current
    AssistSurface(shape = RoundedCornerShape(24.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.assist_overlay_needed), style = MaterialTheme.typography.bodyMedium)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                AppQuietButton(onClick = onClose) { Text(stringResource(R.string.assist_panel_close)) }
                AppPrimaryButton(onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                "package:${context.packageName}".toUri(),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.onFailure { Log.w(TAG, "overlay permission screen failed", it) }
                    onClose()
                }) { Text(stringResource(R.string.assist_overlay_allow)) }
            }
        }
    }
}

/** Waiting calls the panel sends to the chat: a question to answer, a job to review. */
private val ASSIST_CHAT_ONLY_TOOLS = setOf("ask_user", "schedule_job", "workflow_create", "workflow_update")
