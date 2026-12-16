package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.effectiveSource
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.jsonObjectOrNull
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.BubbleChatQuestion
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.ToolResultProvenance
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRenderer
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.DotLoading
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.theme.appSurfaces

// Per-tool icon/title/summary/preview rendering now lives in ToolUIRegistry
// (see message/tools/BuiltinToolUIs.kt). This file only keeps the cross-cutting
// approval-card UI and the interactive ask_user flow, plus the small JSON helper
// they rely on.
private fun JsonElement?.getStringContent(key: String): String? =
    this?.jsonObjectOrNull?.get(key)?.jsonPrimitiveOrNull?.contentOrNull

private const val ASK_USER_TOOL_NAME = "ask_user"

@Composable
fun ChainOfThoughtScope.ChatMessageServerToolStep(tool: UIMessagePart.ServerTool) {
    val loading = !tool.isFinished
    ChainOfThoughtStep(
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.Tools,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = LocalContentColor.current.copy(alpha = 0.7f),
                )
            }
        },
        label = {
            Text(
                text = stringResource(R.string.chat_message_tool_call_generic, tool.toolName),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

/**
 * Parses a tool's output text as JSON for [ToolUIContext.content]. Returns null both
 * when the tool hasn't executed yet and when the output isn't valid JSON (e.g. a
 * truncation notice - see `maybeTruncateToolOutput`), rather than collapsing a parse
 * failure into an empty [JsonObject]: that used to make bespoke card renderers (e.g.
 * search) read "no results" from a result that was never parsed, showing an empty
 * card instead of falling back to the raw-text preview (#93).
 */
internal fun parseToolOutputContent(tool: UIMessagePart.Tool): JsonElement? {
    if (!tool.isExecuted) return null
    return runCatching {
        JsonInstant.parseToJsonElement(
            ToolResultProvenance.textForDisplay(tool.toolName, tool.output)
        )
    }.getOrNull()
}

@Composable
fun ChainOfThoughtScope.ChatMessageToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean = false,
    // Whether a generation is running anywhere in this conversation, independent of
    // `loading` (which is already narrowed to false for an executed tool and can't
    // answer that question - see the rerun-button gate below).
    generationActive: Boolean = loading,
    onToolApproval: ((toolCallId: String, approved: Boolean, reason: String, scope: me.rerere.rikkahub.service.ChatService.ApprovalScope, toolName: String) -> Unit)? = null,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)? = null,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)? = null,
    /** Phase 10 - this tool round is the one the tapped plan step maps to. */
    highlighted: Boolean = false,
    /** Citation handler from the chat level (preview sheets use it too). */
    onClickCitation: ((String) -> Unit)? = null,
) {
    // ask_user 是交互式问答流程, 不走注册式渲染框架
    if (tool.toolName == ASK_USER_TOOL_NAME) {
        AskUserToolStep(tool = tool, loading = loading, onToolAnswer = onToolAnswer)
        return
    }

    val renderer = remember(tool.toolName) { ToolUIRegistry.resolve(tool.toolName) }
    val context = remember(tool, loading, onClickCitation) {
        ToolUIContext(
            tool = tool,
            arguments = tool.inputAsJson(),
            content = parseToolOutputContent(tool),
            loading = loading,
            onClickCitation = onClickCitation,
        )
    }

    var showResult by remember { mutableStateOf(false) }
    var showDenyDialog by remember { mutableStateOf(false) }
    // Key by toolCallId like the file's other per-tool state; an unkeyed
    // value let a recycled row inherit the previous tool's expansion.
    val isPending = tool.isPending
    val isDenied = tool.approvalState is ToolApprovalState.Denied
    // A blocked tool shows a short "Blocked" label; its reason opens with the row.
    var expanded by remember(tool.toolCallId) { mutableStateOf(!isDenied) }
    val images = tool.output.filterIsInstance<UIMessagePart.Image>()
    val audios = tool.output.filterIsInstance<UIMessagePart.Audio>()
    // Text parts nested in tool.output (e.g. run_js's webview payload) that carry
    // rikkahub.webview metadata never reach the top-level Text rendering branch in
    // ChatMessage.kt, since tool output is always folded into this step. Surface them
    // here so skill webview cards (virtual-piano, interactive-map, text-spinner, …) render.
    val webviewParts = tool.output.filterIsInstance<UIMessagePart.Text>()
        .filter { it.hasSkillWebviewMeta() }

    // Summary detection is delegated to the registered renderer; image output, webview
    // cards, and denial reasons are common to all tools.
    // A Termux terminal step links to the session's live view.
    val liveSession = remember(tool.toolCallId, tool.output) { termuxSessionIdOf(tool) }
    // A pending tool asks on a card at the top of the step's content, outside the row that
    // opens the call sheet, so a tap on the card can't open the sheet.
    val showApproval = isPending && onToolApproval != null
    val hasExtraContent = showApproval || renderer.hasSummary(context) || isDenied || images.isNotEmpty() || audios.isNotEmpty() ||
        webviewParts.isNotEmpty() || liveSession != null

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            Box(
                modifier = if (highlighted) {
                    Modifier
                        .border(2.dp, MaterialTheme.colorScheme.primary, CircleShape)
                        .padding(2.dp)
                } else {
                    Modifier
                },
            ) {
                if (loading) {
                    DotLoading(
                        size = 10.dp
                    )
                } else {
                    Icon(
                        imageVector = renderer.icon(context),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (highlighted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            LocalContentColor.current.copy(alpha = 0.7f)
                        }
                    )
                }
            }
        },
        label = {
            // While the card carries the title the row is still the way to the call's details,
            // so it keeps a spoken name.
            val detailsLabel = stringResource(R.string.tool_approval_details)
            Column(modifier = if (showApproval) Modifier.semantics { contentDescription = detailsLabel } else Modifier) {
                if (!showApproval) {
                    Text(
                        text = if (loading) renderer.runningTitle(context) else renderer.title(context),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.shimmer(isLoading = loading),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isDenied) {
                    Text(
                        text = stringResource(deniedLabelRes(tool.approvalState as ToolApprovalState.Denied)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // A call that ran and failed says why, instead of looking like it worked.
                val failure = remember(tool.toolCallId, tool.output) { toolFailureText(tool) }
                if (failure != null && !isDenied) {
                    Text(
                        text = stringResource(R.string.chat_message_tool_failed, failure),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // A tool that could only DISPATCH its command must not look
                // identical to one that read its effect back. Verified tools stay silent.
                effectBadgeFor(parseToolOutputContent(tool))?.let { verdict ->
                    Text(
                        text = stringResource(verdict),
                        style = MaterialTheme.typography.labelSmall,
                        // Sent but not read back is not an error; only a call that did not take is.
                        color = if (verdict == R.string.effect_failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        },
        // Always clickable: upstream now lets the details sheet open before the tool
        // finishes, which also covers the #93 case (a parse failure leaves
        // context.content null even though the tool executed and has raw text worth
        // showing in the preview sheet).
        onClick = { showResult = true },
        contentVisible = expanded || showApproval,
        content = if (hasExtraContent) {
            {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (isPending && onToolApproval != null) {
                        // Per-row in-flight flag to debounce double-taps. Without this, two rapid
                        // clicks on Approve fire handleToolApproval twice — the second cancel()s
                        // the first's resume coroutine mid-flight, wastes the in-flight gen step,
                        // and can race the persisted state mutation. Keyed on toolCallId so a
                        // recomposition for a different tool doesn't carry the flag.
                        var inFlight by remember(tool.toolCallId) { mutableStateOf(false) }
                        // Tools listed in ToolApprovalDefaults.NO_ALWAYS_ALLOW (e.g. mcp_add /
                        // mcp_update — adding an MCP server is a privilege-escalation surface)
                        // drop the Always-Allow button so each call requires fresh confirmation.
                        val allowAlwaysButton = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
                            .allowsAlwaysAllow(tool.toolName)
                        val answer = { scope: me.rerere.rikkahub.service.ChatService.ApprovalScope ->
                            if (!inFlight) {
                                inFlight = true
                                onToolApproval(tool.toolCallId, true, "", scope, tool.toolName)
                            }
                        }
                        // A renderer's own wording names the action, so its detail (or the tool's name)
                        // follows it; the generic request already names the tool.
                        val requestTitle = renderer.approvalTitle(context)
                        // A shell call's review (risk flags, outside text this turn): a flagged call
                        // needs a hold, and one a task grant would not cover offers no grant.
                        val review = remember(tool) { me.rerere.rikkahub.data.ai.tools.ShellRisk.cardReview(tool) }
                        // C1: a read of one host offers "Allow <host> for this task" instead.
                        val hostGrant = remember(tool) { me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantOffered(tool) }
                        // F8 - a tap on Send / Pay / Delete / Accept / Allow names the button and the
                        // app, needs a hold, and is never covered by a chat grant. An OK / Confirm (or a
                        // control with no label) asked about because of outside text in the chat says so
                        // and takes a plain Allow.
                        val sensitive = remember(tool) { me.rerere.rikkahub.data.ai.tools.SensitiveTargets.of(tool) }
                        val cautiousPress = sensitive?.kind?.cautious == true
                        val packages = androidx.compose.ui.platform.LocalContext.current.packageManager
                        val sensitiveApp = sensitive?.packageName?.let { pkg ->
                            remember(pkg) {
                                runCatching {
                                    packages.getApplicationLabel(packages.getApplicationInfo(pkg, 0)).toString()
                                }.onFailure { android.util.Log.w("ChatMessageTools", "no label for $pkg", it) }.getOrDefault(pkg)
                            }
                        }
                        // U2 - a call without wording of its own asks in one plain sentence: the verb,
                        // what it acts on (the button and app a screen call points at), and whether it
                        // can be taken back. A calendar call's is read off the main thread.
                        val sentence = me.rerere.rikkahub.ui.components.message.tools.rememberCardSentence(tool).sentence
                        val plainName = me.rerere.rikkahub.ui.components.message.tools.humanToolName(tool.toolName)
                        val ownTitle = requestTitle?.takeIf { it != plainName }
                        ToolApprovalCard(
                            title = when {
                                sensitive != null -> stringResource(R.string.tool_approval_sensitive_title, sensitive.label, sensitiveApp ?: "")
                                ownTitle != null -> ownTitle
                                else -> stringResource(R.string.tool_approval_sentence, sentence.text)
                            },
                            detail = when {
                                cautiousPress -> stringResource(R.string.tool_approval_press_caution_detail)
                                sensitive != null -> stringResource(R.string.tool_approval_sensitive_detail)
                                ownTitle != null -> renderer.approvalDetail(context) ?: tool.toolName
                                else -> sentence.keyArgs
                            },
                            allowAlways = allowAlwaysButton,
                            enabled = !inFlight,
                            onAllow = { answer(me.rerere.rikkahub.service.ChatService.ApprovalScope.Once) },
                            onAllowChat = { answer(me.rerere.rikkahub.service.ChatService.ApprovalScope.ChatScope) },
                            onAlways = { answer(me.rerere.rikkahub.service.ChatService.ApprovalScope.Always) },
                            onDeny = { if (!inFlight) showDenyDialog = true },
                            // The install tools ask every call, so a chat grant would promise
                            // something the next call does not do.
                            allowChat = tool.toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ARGUMENT_SCOPED &&
                                tool.toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ASK_EVEN_IN_YOLO &&
                                tool.toolName !in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.NO_CHAT_GRANT &&
                                !me.rerere.rikkahub.data.preferences.isWorkspaceToolName(tool.toolName) &&
                                (review?.suspendsGrant != true || hostGrant != null) && sensitive == null,
                            // A flagged call, or one the intent check says does not match the
                            // request, needs a deliberate hold.
                            holdToAllow = (sensitive != null && !cautiousPress) || review?.flags?.isNotEmpty() == true ||
                                me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.results[tool.toolCallId]?.match ==
                                me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Match.NO,
                            // C1: the host grant answers this flagged call too, so it is a hold as well.
                            holdToAllowChat = hostGrant != null,
                            // A shell tool's grant covers one task, not the whole chat; a read of one
                            // host offers that host for the task (C1).
                            allowChatLabel = when {
                                hostGrant != null -> stringResource(R.string.tool_approval_allow_host_task, hostGrant)
                                tool.toolName in me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.TASK_SCOPED_GRANTS ->
                                    stringResource(R.string.tool_approval_allow_task)
                                else -> stringResource(R.string.tool_approval_allow_chat)
                            },
                            // The tool's own icon leads the question, so the card says what is asking.
                            icon = renderer.icon(context),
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
                                // schedule_job is the one approval that AUTHORISES future autonomous
                                // execution, not just one tool. Surface the consequence here so the
                                // user knows what they're approving — every tool the cron prompt
                                // invokes will run without prompts. (HARDLINE blocks still apply.)
                                if (tool.toolName == "schedule_job") {
                                    Text(
                                        text = stringResource(R.string.chat_message_tool_schedule_job_warning),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                    // Surface mode-specific detail so the user sees WHAT will run.
                                    val jobInput = tool.inputAsJson()
                                    val mode = jobInput.getStringContent("mode")
                                    if (mode == "direct") {
                                        val actions = runCatching {
                                            (jobInput as? JsonObject)?.get("actions")
                                                ?.jsonArray
                                        }.getOrNull()
                                        if (actions != null) {
                                            Column {
                                                actions.forEachIndexed { i, el ->
                                                    val obj = el as? JsonObject
                                                    val toolName = obj?.get("tool")?.jsonPrimitive?.contentOrNull ?: "?"
                                                    val args = obj?.get("args")?.toString().orEmpty()
                                                    val truncatedArgs = if (args.length > 120) args.take(120) + "…" else args
                                                    Text(
                                                        text = "  ${i + 1}. $toolName $truncatedArgs",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                        }
                                    } else if (mode == "llm") {
                                        val prompt = jobInput.getStringContent("prompt").orEmpty()
                                        if (prompt.isNotEmpty()) {
                                            val truncatedPrompt = if (prompt.length > 200) prompt.take(200) + "…" else prompt
                                            Text(
                                                text = truncatedPrompt,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                                // MCP control tools: render args via the redacting helper so headers
                                // like Authorization / X-Api-Key never appear plainly in the approval
                                // card. Generic args display would leak them (audit finding).
                                if (tool.toolName.startsWith("mcp_")) {
                                    val mcpRendered = runCatching {
                                        (tool.inputAsJson() as? JsonObject)?.let {
                                            me.rerere.rikkahub.data.ai.mcp.control.McpApprovalRenderer
                                                .render(tool.toolName, it)
                                        }
                                    }.getOrNull()
                                    if (!mcpRendered.isNullOrBlank()) {
                                        Text(
                                            text = mcpRendered,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                // Workflow_* mutators: human-readable approval body ("Create workflow X /
                                // When: WiFi connects to HomeWiFi / Do: 1. ssh_exec_saved(host=home) / …").
                                // Action arg values whose key is in the secret-redaction list are masked.
                                if (me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.isWorkflowTool(tool.toolName)
                                    && tool.toolName !in setOf("workflow_list", "workflow_get")) {
                                    val workflowRendered = runCatching {
                                        me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer
                                            .renderPlain(tool.toolName, tool.input.ifBlank { "{}" })
                                    }.getOrNull()
                                    if (!workflowRendered.isNullOrBlank()) {
                                        Text(
                                            text = workflowRendered,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                // For screen-read tools "Always allow" is really
                                // "this app for 8 hours", so the card names the app the grant would
                                // cover: the one in front when the call asked (T9), or this chat only.
                                if (me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
                                        .isScopedScreenTool(tool.toolName)
                                ) {
                                    val foregroundPackage = me.rerere.rikkahub.service.chat.screenGrantPackage(
                                        tool,
                                        androidx.compose.ui.platform.LocalContext.current.packageName,
                                    )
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
                    renderer.Summary(context)
                    liveSession?.let { session ->
                        val navController = me.rerere.rikkahub.ui.context.LocalNavController.current
                        AppQuietButton(
                            onClick = { navController.navigate(me.rerere.rikkahub.Screen.TermuxSession(session)) },
                            contentPadding = PaddingValues(horizontal = 0.dp),
                        ) {
                            Text(stringResource(R.string.termux_session_watch))
                        }
                    }
                    webviewParts.forEach { webviewPart ->
                        SkillWebviewCardOrNull(part = webviewPart)
                    }
                    if (images.isNotEmpty()) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.wrapContentWidth(),
                        ) {
                            items(images, key = { it.url }) { image ->
                                ZoomableAsyncImage(
                                    model = image.url,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .height(64.dp)
                                        .wrapContentWidth(),
                                )
                            }
                        }
                    }
                    audios.forEach { audio -> InlineAudioPlayer(url = audio.url) }
                    if (isDenied) {
                        val denied = tool.approvalState as ToolApprovalState.Denied
                        val reason = displayDenialReason(denied)
                        Text(
                            text = stringResource(deniedLabelRes(denied)) +
                                if (reason.isNotBlank()) ": $reason" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        } else {
            null
        },
    )

    if (showDenyDialog && onToolApproval != null) {
        ToolDenyReasonDialog(
            onDismiss = { showDenyDialog = false },
            onConfirm = { reason ->
                showDenyDialog = false
                onToolApproval(
                    tool.toolCallId, false, reason,
                    me.rerere.rikkahub.service.ChatService.ApprovalScope.Once,
                    tool.toolName,
                )
            }
        )
    }

    if (showResult) {
        ToolCallSheet(
            tool = tool,
            renderer = renderer,
            context = context,
            generationActive = generationActive,
            onRerunTool = onRerunTool,
            onDismissRequest = { showResult = false },
        )
    }
}

/** A tool call's details (the renderer's preview) and, once it has run, a re-run button. */
@Composable
internal fun ToolCallSheet(
    tool: UIMessagePart.Tool,
    renderer: ToolUIRenderer,
    context: ToolUIContext,
    generationActive: Boolean,
    onRerunTool: (suspend (toolCallId: String) -> me.rerere.rikkahub.service.ChatService.RerunToolResult)?,
    onDismissRequest: () -> Unit,
) {
    AppBottomSheet(
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
        ),
        onDismissRequest = onDismissRequest,
        content = {
            Column {
                renderer.Preview(
                    context = context,
                    onDismissRequest = onDismissRequest,
                )
                // Only offer a re-run once the first attempt has produced output, and
                // never while a generation is in flight for this message - rerunTool
                // itself refuses that case, but hiding the button keeps a click from
                // spinning up just to be told no.
                // Never for a personal read refused as not present (rerunRefusal): it would leave
                // his data in someone else's chat.
                if (tool.isExecuted && !generationActive && onRerunTool != null &&
                    me.rerere.rikkahub.service.chat.rerunRefusal(tool) == null
                ) {
                    val rerunScope = rememberCoroutineScope()
                    val toaster = LocalToaster.current
                    // "context" in this scope is the ToolUIContext passed to renderer.Preview
                    // above, not an android Context - resolve the failure toast's android
                    // Context separately.
                    val androidContext = androidx.compose.ui.platform.LocalContext.current
                    var rerunInFlight by remember(tool.toolCallId) { mutableStateOf(false) }
                    // The sonner toast host lives in the activity window, below the sheet's
                    // own dialog window, so a toast fired while this sheet is open is never
                    // seen. Surface the failure in-sheet too (toast still fires for the
                    // moment right after dismissal).
                    var rerunError by remember(tool.toolCallId) { mutableStateOf<String?>(null) }
                    // A tool that changes something (a message sent, a shell command, a paid call)
                    // asks before running again; a pure read re-runs at once.
                    var confirmRerun by remember(tool.toolCallId) { mutableStateOf(false) }
                    fun startRerun() {
                        if (rerunInFlight) return
                        rerunInFlight = true
                        rerunError = null
                        rerunScope.launch {
                            val result = onRerunTool(tool.toolCallId)
                            rerunInFlight = false
                            if (result is me.rerere.rikkahub.service.ChatService.RerunToolResult.Failure) {
                                val message = androidContext.getString(
                                    R.string.chat_message_tool_rerun_failed,
                                    result.message,
                                )
                                rerunError = message
                                toaster.show(
                                    message = message,
                                    type = ToastType.Error,
                                )
                            }
                        }
                    }
                    me.rerere.rikkahub.ui.components.ui.AppConfirmDialog(
                        show = confirmRerun,
                        title = androidx.compose.ui.res.stringResource(R.string.chat_message_tool_rerun_confirm_title),
                        confirmText = androidx.compose.ui.res.stringResource(R.string.chat_message_tool_rerun_confirm_run),
                        dismissText = androidx.compose.ui.res.stringResource(R.string.cancel),
                        onConfirm = {
                            confirmRerun = false
                            startRerun()
                        },
                        onDismiss = { confirmRerun = false },
                    ) {
                        Text(androidx.compose.ui.res.stringResource(R.string.chat_message_tool_rerun_confirm_text, tool.toolName))
                    }
                    // navigationBarsPadding on this wrapper (not just the button) keeps the
                    // whole action row - button and error text - out of the gesture-nav inset
                    // band on edge-to-edge devices; without it the row rendered flush against
                    // the bottom edge and taps landing there never reached the button.
                    Column(modifier = Modifier.navigationBarsPadding()) {
                        rerunError?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            AppQuietButton(
                                onClick = {
                                    if (rerunNeedsConfirm(tool.toolName)) confirmRerun = true else startRerun()
                                },
                                enabled = !rerunInFlight,
                            ) {
                                if (rerunInFlight) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        imageVector = HugeIcons.Refresh03,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.chat_message_tool_rerun),
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainOfThoughtScope.AskUserToolStep(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onToolAnswer: ((toolCallId: String, answer: String) -> Unit)?,
) {
    val isPending = tool.isPending
    val isAnswered = tool.approvalState is ToolApprovalState.Answered
    val arguments = tool.inputAsJson()

    // Parse questions from arguments
    val questions = remember(arguments) {
        runCatching {
            arguments.jsonObject["questions"]?.jsonArray?.map { q ->
                val obj = q.jsonObject
                AskUserQuestion(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: "",
                    question = obj["question"]?.jsonPrimitive?.contentOrNull ?: "",
                    options = obj["options"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList(),
                    selectionType = obj["selection_type"]?.jsonPrimitive?.contentOrNull ?: "text"
                )
            } ?: emptyList()
        }.getOrElse { emptyList() }
    }

    // Track answers for text/single questions
    val answers = remember { mutableStateMapOf<String, String>() }
    // Track selected options for multi questions
    val multiAnswers = remember { mutableStateMapOf<String, Set<String>>() }

    val firstQuestion = questions.firstOrNull()?.question ?: "..."

    var expanded by remember { mutableStateOf(true) }

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        icon = {
            if (loading) {
                DotLoading(size = 10.dp)
            } else {
                Icon(
                    imageVector = HugeIcons.BubbleChatQuestion,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = LocalContentColor.current.copy(alpha = 0.7f)
                )
            }
        },
        label = {
            Text(
                text = if (questions.size <= 1) firstQuestion else stringResource(
                    R.string.chat_message_tool_ask_questions,
                    questions.size
                ),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.shimmer(isLoading = loading),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        content = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                questions.forEach { q ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = q.question,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )

                        if (isPending && onToolAnswer != null) {
                            if (q.options.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    q.options.forEach { option ->
                                        val selectedOptions = multiAnswers[q.id] ?: emptySet()
                                        AppFilterChip(
                                            selected = if (q.selectionType == "multi") {
                                                option in selectedOptions
                                            } else {
                                                answers[q.id] == option
                                            },
                                            onClick = {
                                                if (q.selectionType == "multi") {
                                                    multiAnswers[q.id] = if (option in selectedOptions) {
                                                        selectedOptions - option
                                                    } else {
                                                        selectedOptions + option
                                                    }
                                                } else {
                                                    answers[q.id] = option
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = option,
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            },
                                        )
                                    }
                                }
                            }

                            AppTextField(
                                value = answers[q.id] ?: "",
                                onValueChange = { answers[q.id] = it },
                                modifier = Modifier.fillMaxWidth(),
                                textStyle = MaterialTheme.typography.bodySmall,
                                singleLine = false,
                                minLines = 1,
                                maxLines = 3,
                            )
                        } else if (isAnswered) {
                            // Show the user's answer
                            val answeredState = tool.approvalState as ToolApprovalState.Answered
                            val answerJson = runCatching {
                                JsonInstant.parseToJsonElement(answeredState.answer)
                            }.getOrNull()
                            val answerText = answerJson?.jsonObject?.get("answers")
                                ?.jsonObject?.get(q.id)?.jsonPrimitive?.contentOrNull
                                ?: answeredState.answer
                            Text(
                                text = answerText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                // Submit button
                if (isPending && onToolAnswer != null) {
                    AppSecondaryButton(
                        onClick = {
                            val answerPayload = buildJsonObject {
                                put("answers", buildJsonObject {
                                    questions.forEach { q ->
                                        when (q.selectionType) {
                                            "multi" -> put(q.id, JsonPrimitive(
                                                (multiAnswers[q.id].orEmpty().toList() +
                                                    listOfNotNull(answers[q.id]?.takeIf { it.isNotBlank() }))
                                                    .joinToString(", ")
                                            ))
                                            else -> put(q.id, JsonPrimitive(answers[q.id] ?: ""))
                                        }
                                    }
                                })
                            }
                            onToolAnswer(tool.toolCallId, answerPayload.toString())
                        },
                        enabled = questions.all { q ->
                            when (q.selectionType) {
                                "multi" -> !multiAnswers[q.id].isNullOrEmpty() || !answers[q.id].isNullOrBlank()
                                else -> !answers[q.id].isNullOrBlank()
                            }
                        },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Tick01,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.chat_message_tool_submit),
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                }
            }
        },
    )
}

private data class AskUserQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
    val selectionType: String = "text", // "text" | "single" | "multi"
)

@Composable
private fun ToolDenyReasonDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var reason by remember { mutableStateOf("") }

    AlertDialog(
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(R.string.chat_message_tool_deny_dialog_title))
        },
        text = {
            AppTextField(
                value = reason,
                onValueChange = { reason = it },
                labelText = stringResource(R.string.chat_message_tool_deny_dialog_hint),
                modifier = Modifier.fillMaxWidth(),
                singleLine = false,
                minLines = 2,
                maxLines = 4
            )
        },
        confirmButton = {
            AppPrimaryButton(onClick = { onConfirm(reason) }) {
                Text(stringResource(R.string.chat_message_tool_deny))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

/**
 * The tmux session a Termux session step drove: the session_id argument (send/read/kill) or, for
 * termux_session_start, the id its result returned. Null for every other tool.
 */
internal fun termuxSessionIdOf(tool: UIMessagePart.Tool): String? {
    if (!tool.toolName.startsWith("termux_session_") || tool.toolName == "termux_session_list") return null
    val fromInput = runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(tool.input)
            .let { it as? kotlinx.serialization.json.JsonObject }
            ?.get("session_id")
            ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
    }.getOrNull()
    val fromOutput = tool.output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { part ->
        Regex("\"session_id\"\\s*:\\s*\"(rk_[A-Za-z0-9_]+)\"").find(part.text)?.groupValues?.get(1)
    }
    return (fromInput ?: fromOutput)?.takeIf { it.startsWith("rk_") }
}

/** Re-running asks first unless the tool only reads (a known read-only or remote-read tool). */
internal fun rerunNeedsConfirm(toolName: String): Boolean =
    me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES[toolName] !in me.rerere.rikkahub.data.ai.tools.AUTO_APPROVED_POLICY_CLASSES

/** The short label for a call that did not run, by why it did not run. */
/**
 * The plain-words failure of a call that ran but returned an error envelope (its human_error,
 * else its error code and detail), or null when it did not fail.
 */
internal fun toolFailureText(tool: UIMessagePart.Tool): String? {
    if (!tool.isExecuted) return null
    val envelope = (parseToolOutputContent(tool) as? kotlinx.serialization.json.JsonObject) ?: return null
    fun field(key: String) = (envelope[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val error = envelope["error"] ?: return null
    if (error is kotlinx.serialization.json.JsonNull) return null
    field("human_error")?.let { return it.take(200) }
    val code = field("error")?.replace('_', ' ') ?: "error"
    return (field("detail")?.let { "$code: $it" } ?: code).take(200)
}

/**
 * A denial's reason for the row. An app-side failure ("generation_failed: IOException: ...")
 * loses its code and class name; the label already says it did not run.
 */
internal fun displayDenialReason(denied: ToolApprovalState.Denied): String =
    if (denied.effectiveSource == me.rerere.ai.ui.DenialSource.GENERATION_FAILED) {
        denied.reason.replace(Regex("""^generation_failed:\s*([A-Za-z0-9_.$]+:\s*)?"""), "")
    } else {
        denied.reason
    }

internal fun deniedLabelRes(denied: ToolApprovalState.Denied): Int = when (denied.effectiveSource) {
    me.rerere.ai.ui.DenialSource.USER -> R.string.chat_message_tool_denied
    me.rerere.ai.ui.DenialSource.SAFETY_FLOOR -> R.string.chat_message_tool_blocked
    me.rerere.ai.ui.DenialSource.UNATTENDED -> R.string.chat_message_tool_needs_live
    me.rerere.ai.ui.DenialSource.NOT_PRESENT -> R.string.chat_message_tool_not_present
    me.rerere.ai.ui.DenialSource.INTERRUPTED -> R.string.chat_message_tool_interrupted
    me.rerere.ai.ui.DenialSource.GENERATION_FAILED,
    me.rerere.ai.ui.DenialSource.TRUNCATED,
    me.rerere.ai.ui.DenialSource.TURN_ENDED -> R.string.chat_message_tool_not_run
}
