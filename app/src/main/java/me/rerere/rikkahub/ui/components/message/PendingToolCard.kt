package me.rerere.rikkahub.ui.components.message

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.service.ChatService.ApprovalScope
import me.rerere.rikkahub.service.chat.screenGrantPackage
import me.rerere.rikkahub.ui.components.message.tools.CardLine
import me.rerere.rikkahub.ui.components.message.tools.JobApprovalNote
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRenderer
import me.rerere.rikkahub.ui.components.message.tools.WholeArguments
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import me.rerere.rikkahub.ui.components.message.tools.rememberCardSentence
import me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer

/**
 * A waiting call on its approval card, with everything he decides by: what it does, what it can't
 * take back, its arguments in full, and which answers it takes. The one place for those rules: the
 * chat draws it, and so does the in-app browser, over the page the call is about.
 */
@Composable
internal fun PendingToolCard(
    renderer: ToolUIRenderer,
    context: ToolUIContext,
    enabled: Boolean,
    onAllow: (ApprovalScope) -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier,
    /** False where the card only answers this call or this chat: a grant for good is given in the chat. */
    offerAlways: Boolean = true,
) {
    val tool = context.tool
    // A renderer's own wording names the action, so its detail (or the tool's name)
    // follows it; the generic request already names the tool.
    val requestTitle = renderer.approvalTitle(context)
    // A shell call's review (risk flags, outside text this turn): a flagged call
    // needs a hold, and one a task grant would not cover offers no grant.
    val review = remember(tool) { ShellRisk.cardReview(tool) }
    // C1: a read of one host offers "Allow <host> for this task" instead.
    val hostGrant = remember(tool) { ToolApprovalDefaults.hostGrantOffered(tool) }
    val grantOffer = remember(tool) { ToolApprovalDefaults.grantOffer(tool) }
    // F8 - a tap on Send / Pay / Delete / Accept / Allow names the button and the
    // app, needs a hold, and is never covered by a chat grant. An OK / Confirm (or a
    // control with no label) asked about because of outside text in the chat says so
    // and takes a plain Allow.
    val sensitive = remember(tool) { SensitiveTargets.of(tool) }
    val cautiousPress = sensitive?.kind?.cautious == true
    val packages = LocalContext.current.packageManager
    val sensitiveApp = sensitive?.packageName?.let { pkg ->
        remember(pkg) {
            runCatching {
                packages.getApplicationLabel(packages.getApplicationInfo(pkg, 0)).toString()
            }.onFailure { Log.w("PendingToolCard", "no label for $pkg", it) }.getOrDefault(pkg)
        }
    }
    // U2 - a call without wording of its own asks in one plain sentence: the verb,
    // what it acts on (the button and app a screen call points at), and whether it
    // can be taken back. A calendar call's is read off the main thread.
    val sentence = rememberCardSentence(tool).sentence
    val plainName = humanToolName(tool.toolName)
    val ownTitle = requestTitle?.takeIf { it != plainName }
    ToolApprovalCard(
        title = when {
            sensitive != null -> stringResource(R.string.tool_approval_sensitive_title, sensitive.label, sensitiveApp ?: "")
            ownTitle != null -> ownTitle
            else -> stringResource(R.string.tool_approval_sentence, sentence.text)
        },
        detail = when {
            sensitive?.label == SensitiveTargets.NO_ANSWER_LABEL ->
                stringResource(R.string.tool_approval_press_no_answer_detail)
            cautiousPress -> stringResource(R.string.tool_approval_press_caution_detail)
            sensitive != null -> stringResource(R.string.tool_approval_sensitive_detail)
            ownTitle != null -> renderer.approvalDetail(context) ?: tool.toolName
            else -> sentence.keyArgs
        },
        // Tools listed in ToolApprovalDefaults.NO_ALWAYS_ALLOW (e.g. mcp_add / mcp_update: adding
        // an MCP server is a privilege-escalation surface) drop the Always button, so each call
        // requires fresh confirmation.
        allowAlways = offerAlways && ToolApprovalDefaults.allowsAlwaysAllow(tool.toolName),
        enabled = enabled,
        onAllow = { onAllow(ApprovalScope.Once) },
        onAllowChat = { onAllow(ApprovalScope.ChatScope) },
        onAlways = { onAllow(ApprovalScope.Always) },
        onDeny = onDeny,
        // The install tools ask every call, so a chat grant would promise
        // something the next call does not do (the rule the web companion reads too).
        allowChat = grantOffer != null,
        // A flagged call, or one the intent check says does not match the
        // request, needs a deliberate hold.
        holdToAllow = (sensitive != null && !cautiousPress) || review?.flags?.isNotEmpty() == true ||
            TermuxIntentCheck.results[tool.toolCallId]?.match == TermuxIntentCheck.Match.NO,
        // C1: the host grant answers this flagged call too, so it is a hold as well.
        holdToAllowChat = hostGrant != null,
        // A shell tool's grant covers one task, not the whole chat; a read of one
        // host offers that host for the task (C1).
        allowChatLabel = when (grantOffer?.scope) {
            ToolApprovalDefaults.GrantOffer.Scope.HOST ->
                stringResource(R.string.tool_approval_allow_host_task, grantOffer?.host.orEmpty())
            ToolApprovalDefaults.GrantOffer.Scope.TASK ->
                stringResource(R.string.tool_approval_allow_task)
            else -> stringResource(R.string.tool_approval_allow_chat)
        },
        // The tool's own icon leads the question, so the card says what is asking.
        icon = renderer.icon(context),
        modifier = modifier,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // U2 - what it can't take back, and the spot it will touch.
            if (sentence.irreversible && sensitive == null) {
                Text(
                    text = stringResource(R.string.tool_approval_cant_undo),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            ApprovalCropImage(tool.toolCallId)
            // Fix round 1 (m9): what "Allow <host> for this task" covers, exactly.
            if (hostGrant != null) {
                Text(
                    text = stringResource(R.string.tool_approval_host_task_note, hostGrant),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            renderer.ApprovalBody(context)
            // MCP control tools: render args via the redacting helper so headers
            // like Authorization / X-Api-Key never appear plainly in the approval
            // card. Generic args display would leak them (audit finding).
            val mcpRendered = if (tool.toolName.startsWith("mcp_")) {
                runCatching {
                    (tool.inputAsJson() as? JsonObject)?.let {
                        McpApprovalRenderer.render(tool.toolName, it)
                    }
                }.getOrNull()
            } else {
                null
            }
            if (!mcpRendered.isNullOrBlank()) {
                Text(
                    text = mcpRendered,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Workflow_* mutators: human-readable approval body ("Create workflow X /
            // When: WiFi connects to HomeWiFi / Do: 1. ssh_exec_saved(host=home) / …").
            // Action arg values whose key is in the secret-redaction list are masked.
            if (WorkflowApprovalRenderer.isWorkflowTool(tool.toolName)
                && tool.toolName !in setOf("workflow_list", "workflow_get")) {
                val workflowRendered = runCatching {
                    WorkflowApprovalRenderer.renderPlain(tool.toolName, tool.input.ifBlank { "{}" })
                }.getOrNull()
                if (!workflowRendered.isNullOrBlank()) {
                    Text(
                        text = workflowRendered,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            JobApprovalNote(tool.toolName, tool.inputAsJson())
            // What the lines above do not show in full, whole: he approves what he can read.
            if (mcpRendered.isNullOrBlank()) {
                val cardLine = when {
                    sensitive != null -> CardLine.Sentence(emptySet())
                    ownTitle != null -> CardLine.Words(ownTitle + "\n" + renderer.approvalDetail(context).orEmpty())
                    sentence.keyArgs != null -> CardLine.Arguments
                    else -> CardLine.Sentence(sentence.says)
                }
                WholeArguments(tool, cardLine)
            }
            if (tool.toolName == "skill_install_from_url") {
                Text(
                    text = stringResource(R.string.tool_approval_skill_url_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // schedule_job is the one approval that AUTHORISES future autonomous
            // execution, not just one tool. Surface the consequence here so the
            // user knows what they're approving — every tool the cron prompt
            // invokes will run without prompts. (HARDLINE blocks still apply.)
            // Its prompt or tool calls are above, whole.
            if (tool.toolName == "schedule_job") {
                Text(
                    text = stringResource(R.string.chat_message_tool_schedule_job_warning),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            // For screen-read tools "Always allow" is really
            // "this app for 8 hours", so the card names the app the grant would
            // cover: the one in front when the call asked (T9), or this chat only.
            if (offerAlways && ToolApprovalDefaults.isScopedScreenTool(tool.toolName)) {
                val foregroundPackage = screenGrantPackage(tool, LocalContext.current.packageName)
                Text(
                    text = if (foregroundPackage != null) {
                        stringResource(R.string.chat_message_tool_screen_scope, foregroundPackage)
                    } else {
                        stringResource(R.string.chat_message_tool_screen_scope_unknown)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
