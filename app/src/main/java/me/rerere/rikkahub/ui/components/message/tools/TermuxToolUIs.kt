package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ComputerTerminal01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.ShellApprovalText
import me.rerere.rikkahub.data.ai.tools.ShellApprovalText.Kind

/**
 * The Termux tools that change something. Their approval card shows exactly what will run or be
 * written - every line, with hidden characters written out - instead of only the tool's name.
 */
private class TermuxApprovalToolUI(
    override val toolName: String,
    private val approvalTitleRes: Int,
    private val titleRes: Int = R.string.tool_ui_termux,
) : ToolUIRenderer {
    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun title(context: ToolUIContext): String {
        val body = remember(context.arguments) { ShellApprovalText.body(toolName, context.arguments) }
        val preview = body?.target ?: body?.text?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        if (preview.isBlank()) return stringResource(R.string.chat_message_tool_call_generic, toolName)
        val clipped = if (preview.length > TITLE_MAX_CHARS) preview.take(TITLE_MAX_CHARS) + "…" else preview
        return stringResource(titleRes, clipped)
    }

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? {
        val body = remember(context.arguments) { ShellApprovalText.body(toolName, context.arguments) }
        return stringResource(if (body?.kind == Kind.APPEND) R.string.termux_approval_append else approvalTitleRes)
    }

    override fun approvalDetail(context: ToolUIContext): String? =
        ShellApprovalText.body(toolName, context.arguments)?.target

    private fun liveKeyOf(context: ToolUIContext): String? =
        if (toolName != "termux_run_command" || context.tool.isExecuted) null else context.tool.toolCallId

    private fun undoIdOf(context: ToolUIContext): String? =
        if (!context.tool.isExecuted) null else context.content.getStringContent("undo_id")

    /** A running command's output so far (fast bridge); after a change, its Undo button. */
    override fun hasSummary(context: ToolUIContext): Boolean =
        me.rerere.rikkahub.data.ai.tools.local.TermuxLive.of(liveKeyOf(context)) != null || undoIdOf(context) != null

    @Composable
    override fun Summary(context: ToolUIContext) {
        me.rerere.rikkahub.data.ai.tools.local.TermuxLive.of(liveKeyOf(context))?.let { LiveBox(it) }
        undoIdOf(context)?.let { UndoButton(it) }
    }

    @Composable
    override fun ApprovalBody(context: ToolUIContext) = ShellCallApprovalBody(toolName, context)

    private companion object {
        const val TITLE_MAX_CHARS = 40
    }
}

internal val TermuxRunCommandToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("termux_run_command", R.string.termux_approval_run)
internal val TermuxWriteFileToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("termux_write_file", R.string.termux_approval_write)
internal val TermuxEditFileToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("termux_edit_file", R.string.termux_approval_edit)
internal val TermuxSessionStartToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("termux_session_start", R.string.termux_approval_session_start)
internal val TermuxSessionSendToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("termux_session_send", R.string.termux_approval_session_send)
internal val ShizukuExecToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("shizuku_exec", R.string.shell_approval_shizuku, R.string.tool_ui_shell)
internal val SshExecToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("ssh_exec", R.string.shell_approval_ssh, R.string.tool_ui_shell)
internal val SshExecSavedToolUI: ToolUIRenderer =
    TermuxApprovalToolUI("ssh_exec_saved", R.string.shell_approval_ssh, R.string.tool_ui_shell)

/**
 * The card body of every shell call, Termux's and the workspace's: what its review flags, the
 * intent check's line when there is one, and the whole call.
 */
@Composable
internal fun ShellCallApprovalBody(toolName: String, context: ToolUIContext) {
    val body = remember(context.arguments) { ShellApprovalText.body(toolName, context.arguments) } ?: return
    val review = remember(context.tool) { me.rerere.rikkahub.data.ai.tools.ShellRisk.cardReview(context.tool) }
    review?.let { ReviewLines(it) }
    me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.results[context.tool.toolCallId]?.let { IntentLine(it) }
    TermuxApprovalBody(body)
}

@Composable
internal fun TermuxApprovalBody(body: ShellApprovalText.Body) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // The card's own line names the file, session or host too, but a long one is cut there.
        body.target?.takeIf { it.length > CARD_LINE_CHARS }?.let { CodeBox(it) }
        body.workingDir?.let {
            Text(stringResource(R.string.termux_approval_in_dir, it), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if ("background" in body.modes) {
            Text(stringResource(R.string.shell_approval_background), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (body.lineCount > 1) {
            Text(
                pluralStringResource(R.plurals.termux_approval_lines, body.lineCount, body.lineCount),
                style = MaterialTheme.typography.labelSmall,
                color = muted,
            )
        }
        if (body.hiddenCount > 0) {
            Text(
                pluralStringResource(R.plurals.termux_approval_hidden, body.hiddenCount, body.hiddenCount),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (body.replaced != null) {
            Text(stringResource(R.string.termux_approval_replace), style = MaterialTheme.typography.labelSmall, color = muted)
            CodeBox(body.replaced)
            Text(stringResource(R.string.termux_approval_with), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (body.text.isNotEmpty() || body.keys.isEmpty()) {
            CodeBox(body.text.ifEmpty { stringResource(R.string.termux_approval_empty) })
        }
        if (body.pressesEnter) {
            Text(stringResource(R.string.termux_approval_enter), style = MaterialTheme.typography.labelSmall, color = muted)
        }
        if (body.keys.isNotEmpty()) {
            Text(
                stringResource(R.string.termux_approval_keys, body.keys.joinToString(" ")),
                style = MaterialTheme.typography.labelSmall,
                color = muted,
            )
        }
    }
}

/** What deserves a second look, in plain words, red: the flags and where outside text came from. */
@Composable
private fun ReviewLines(review: me.rerere.rikkahub.data.ai.tools.ShellRisk.Review) {
    val error = MaterialTheme.colorScheme.error
    review.untrustedSource?.let {
        Text(stringResource(R.string.shell_review_untrusted, it), style = MaterialTheme.typography.labelMedium, color = error)
    }
    review.flags.forEach { flag ->
        val res = when (flag) {
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.NETWORK -> R.string.shell_flag_network
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.PIPE_TO_INTERPRETER -> R.string.shell_flag_pipe_to_interpreter
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.DECODE_EVAL -> R.string.shell_flag_decode_eval
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.DELETE -> R.string.shell_flag_delete
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.STARTUP_FILE -> R.string.shell_flag_startup_file
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.CREDENTIAL_PATH -> R.string.shell_flag_credential_path
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.RUNS_AGENT_FILE -> R.string.shell_flag_runs_agent_file
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.CAPTURE -> R.string.shell_flag_capture
            me.rerere.rikkahub.data.ai.tools.ShellRisk.Flag.SMS_OR_CALL -> R.string.shell_flag_sms_or_call
        }
        Text("• " + stringResource(res), style = MaterialTheme.typography.labelMedium, color = error)
    }
}

/** Puts back what the change replaced (the owner's own action: no approval). */
@Composable
private fun UndoButton(id: String) {
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val toaster = me.rerere.rikkahub.ui.context.LocalToaster.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val done = me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.undone[id] == true
    val resources = androidx.compose.ui.platform.LocalResources.current
    me.rerere.rikkahub.ui.components.ui.AppQuietButton(
        onClick = {
            busy = true
            scope.launch {
                val outcome = me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.undo(appContext, id)
                busy = false
                val msg = when (outcome) {
                    me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.Outcome.Restored -> R.string.termux_undo_done
                    me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.Outcome.ChangedSince -> R.string.termux_undo_changed
                    me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.Outcome.Gone -> R.string.termux_undo_gone
                    is me.rerere.rikkahub.data.ai.tools.local.TermuxUndo.Outcome.Failed -> R.string.termux_undo_failed
                }
                toaster.show(resources.getString(msg))
            }
        },
        enabled = !busy && !done,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp),
    ) {
        Text(stringResource(if (done) R.string.termux_undo_undone else R.string.termux_undo))
    }
}

/** The fast model's one-line reading of the command; red when it does not match the request. */
@Composable
private fun IntentLine(verdict: me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Verdict) {
    val mismatch = verdict.match == me.rerere.rikkahub.data.ai.tools.TermuxIntentCheck.Match.NO
    Text(
        text = stringResource(if (mismatch) R.string.shell_intent_mismatch else R.string.shell_intent_what, verdict.what),
        style = MaterialTheme.typography.labelMedium,
        color = if (mismatch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** Like [CodeBox], kept scrolled to the newest line. */
@Composable
private fun LiveBox(text: String) {
    val scroll = rememberScrollState()
    androidx.compose.runtime.LaunchedEffect(text) { scroll.scrollTo(scroll.maxValue) }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(scroll)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

/** Soft-wrapped, never clipped: a long command scrolls inside the card instead of being cut. */
@Composable
internal fun CodeBox(text: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 320.dp)
            .clip(MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            fontSize = 12.sp,
            lineHeight = 16.sp,
        )
    }
}

/** A Termux read outside home asks first (termux_read_file); the card names the path. */
internal object TermuxReadFileToolUI : ToolUIRenderer {
    override val toolName: String = "termux_read_file"

    override fun icon(context: ToolUIContext): ImageVector = HugeIcons.ComputerTerminal01

    @Composable
    override fun approvalTitle(context: ToolUIContext): String? = stringResource(R.string.termux_approval_read)

    override fun approvalDetail(context: ToolUIContext): String? = context.arguments.getStringContent("path")
}
