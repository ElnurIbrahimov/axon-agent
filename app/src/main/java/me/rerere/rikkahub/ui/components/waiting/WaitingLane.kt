package me.rerere.rikkahub.ui.components.waiting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.chat.WaitingOnOwner
import me.rerere.rikkahub.service.chat.shadeOffersToolDecision
import me.rerere.rikkahub.ui.context.LocalToaster
import kotlinx.coroutines.launch
import me.rerere.rikkahub.ui.components.message.ApprovalCropImage
import me.rerere.rikkahub.ui.components.message.ToolApprovalCard
import me.rerere.rikkahub.ui.components.message.tools.CardSentence
import me.rerere.rikkahub.ui.components.message.tools.rememberCardSentence
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.overlay.AxonOrb
import me.rerere.rikkahub.ui.overlay.OrbState
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/*
 * U1 - the "waiting on you" lane: every chat whose reply waits on the owner (a step to approve, a
 * question to answer) as an amber orb in the chat header, a ring in the drawer and the first
 * section of Today. Each item is that chat's approval card, answered in place when the whole call
 * fits on it and the shade could answer it too; otherwise it opens the chat.
 */

/** The amber orb before the chat title: something in another chat waits. */
@Composable
fun WaitingOrbButton(count: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val description = stringResource(R.string.waiting_on_you_count, count)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick, role = Role.Button, onClickLabel = description)
            .semantics { contentDescription = description },
    ) {
        AxonOrb(state = OrbState.NEEDS_YOU, size = 20.dp)
    }
}

/** The lane as a sheet: one card per waiting chat. Closes itself when nothing waits any more. */
@Composable
fun WaitingSheet(items: List<WaitingOnOwner>, onDismiss: () -> Unit, onOpen: (Uuid) -> Unit) {
    LaunchedEffect(items.isEmpty()) { if (items.isEmpty()) onDismiss() }
    AppBottomSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.waiting_on_you_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(items, key = { it.conversationId.toString() }) { item -> WaitingCard(item, onOpen) }
        }
    }
}

/** One waiting chat: its name, then its approval card (or its question). */
@Composable
fun WaitingCard(item: WaitingOnOwner, onOpen: (Uuid) -> Unit, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = item.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp),
        )
        if (item.isQuestion) {
            QuestionCard(item, onOpen)
        } else {
            ApprovalItem(item, onOpen)
        }
    }
}

@Composable
private fun QuestionCard(item: WaitingOnOwner, onOpen: (Uuid) -> Unit) {
    AppCard(onClick = { onOpen(item.conversationId) }, contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = item.question ?: stringResource(R.string.waiting_question_default),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            AppPrimaryButton(onClick = { onOpen(item.conversationId) }) { Text(stringResource(R.string.waiting_answer)) }
        }
    }
}

@Composable
private fun ApprovalItem(item: WaitingOnOwner, onOpen: (Uuid) -> Unit) {
    val chatService = koinInject<ChatService>()
    val tool = item.tool
    val card = rememberCardSentence(tool)
    val sentence = card.sentence
    val sensitive = remember(tool) { SensitiveTargets.of(tool) }
    val review = remember(tool) { ShellRisk.cardReview(tool) }
    var inFlight by remember(tool.toolCallId) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val alreadyHandled = stringResource(R.string.tool_approval_already_handled)
    val title = stringResource(R.string.tool_approval_sentence, sentence.text)
    val detail = if (item.count > 1) stringResource(R.string.waiting_more_in_chat, item.count - 1) else sentence.keyArgs
    fun answer(approved: Boolean) {
        if (inFlight) return
        inFlight = true
        // Answered elsewhere meanwhile (the chat, the shade, Telegram): it says so.
        scope.launch {
            val applied = chatService.answerToolApproval(
                conversationId = item.conversationId,
                toolCallId = tool.toolCallId,
                approved = approved,
                toolName = tool.toolName,
            )
            if (!applied) toaster.show(alreadyHandled)
        }
    }

    val notes: @Composable () -> Unit = {
        if (sentence.irreversible) {
            Text(
                text = stringResource(R.string.tool_approval_cant_undo),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        ApprovalCropImage(tool.toolCallId)
    }
    if (canApproveInLane(tool, card)) {
        ToolApprovalCard(
            title = title,
            detail = detail,
            allowAlways = false,
            allowChat = false,
            enabled = !inFlight,
            holdToAllow = (sensitive != null && !sensitive.kind.cautious) || review?.flags?.isNotEmpty() == true ||
                TermuxIntentCheck.results[tool.toolCallId]?.match == TermuxIntentCheck.Match.NO,
            onAllow = { answer(true) },
            onAllowChat = {},
            onAlways = {},
            onDeny = { answer(false) },
        ) {
            notes()
            AppQuietButton(onClick = { onOpen(item.conversationId) }) { Text(stringResource(R.string.waiting_open_chat)) }
        }
    } else {
        // The whole call does not fit here: the chat shows it in full before it can run.
        AppCard(contentPadding = PaddingValues(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                detail?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                notes()
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppPrimaryButton(onClick = { onOpen(item.conversationId) }, enabled = !inFlight) {
                        Text(stringResource(R.string.waiting_open_chat))
                    }
                    AppQuietButton(onClick = { answer(false) }, enabled = !inFlight) {
                        Text(stringResource(R.string.chat_message_tool_deny))
                    }
                }
            }
        }
    }
}

/**
 * Whether the lane may approve [tool] in place: the card shows the whole call (and a calendar
 * call's event has been read), the notification shade could answer it too, and it has no card body
 * of its own (a job's prompt, a workflow's steps, an MCP server's settings).
 */
internal fun canApproveInLane(tool: UIMessagePart.Tool, card: CardSentence): Boolean =
    card.ready &&
        card.sentence.complete &&
        shadeOffersToolDecision(tool.toolName, tool.input) &&
        tool.toolName !in RICH_CARDS &&
        !tool.toolName.startsWith("workflow_") &&
        !(tool.toolName.startsWith("mcp_") && !tool.toolName.startsWith("mcp__"))

private val RICH_CARDS = setOf("schedule_job", "edit_job")
