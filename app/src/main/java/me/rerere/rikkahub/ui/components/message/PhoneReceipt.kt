package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.ui.components.message.tools.ApprovalTarget
import me.rerere.rikkahub.ui.components.message.tools.approvalSentence
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppConfirmDialog
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.overlay.OverlayStyle
import me.rerere.rikkahub.workflow.model.RecordedGrant
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowConstants
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.recordedActionsHash
import me.rerere.rikkahub.workflow.repository.WorkflowRepository
import org.koin.compose.koinInject

/*
 * U4 - "what changed on your phone": a turn that changed something gets one quiet line under its
 * steps, built from the tools' own effect verdicts. A tap opens each change (its words, how well
 * it is known to have happened, the picture of the spot when it asked, what appeared after), and
 * the steps a workflow can replay can be saved as one.
 */

/** One step of a turn that changed something, with how well it is known to have happened. */
internal data class ChangedStep(
    val tool: UIMessagePart.Tool,
    /** "Tapped “Send” in WhatsApp". */
    val words: String,
    /** verified | dispatched | unknown | failed */
    val effect: String,
    /** What appeared on the screen after it (screen steps), a few lines. */
    val appeared: List<String>,
)

/** The steps of a turn that changed something: those whose result carries an effect verdict. */
internal fun changedSteps(tools: List<UIMessagePart.Tool>): List<ChangedStep> = tools.mapNotNull { tool ->
    val envelope = parseToolOutputContent(tool) as? JsonObject ?: return@mapNotNull null
    val effect = (envelope["effect"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
    val target = ApprovalPoint.of(tool)?.let { ApprovalTarget(it.label, null) }
    ChangedStep(
        tool = tool,
        words = pastTense(approvalSentence(tool.toolName, tool.inputAsJson(), target).text),
        effect = effect,
        appeared = appearedLines(envelope),
    )
}

/** How many [changed] steps could not be confirmed (their effect is dispatched or unknown). */
internal fun unconfirmedCount(changed: List<ChangedStep>): Int =
    changed.count { it.effect == "dispatched" || it.effect == "unknown" }

/** "Tap “Send”" reads "Tapped “Send”": the receipt speaks of what was done. */
internal fun pastTense(sentence: String): String {
    val verb = sentence.substringBefore(' ')
    return PAST[verb]?.let { it + sentence.substring(verb.length) } ?: sentence
}

private val PAST = mapOf(
    "Tap" to "Tapped", "Long-press" to "Long-pressed", "Press" to "Pressed", "Type" to "Typed",
    "Swipe" to "Swiped", "Scroll" to "Scrolled", "Open" to "Opened", "Send" to "Sent",
    "Schedule" to "Scheduled", "Delete" to "Deleted", "Add" to "Added", "Write" to "Wrote",
    "Download" to "Downloaded", "Share" to "Shared", "Run" to "Ran", "Take" to "Took", "Reply" to "Replied",
)

/** The lines a screen step's "changes" says appeared, without their node ids. */
private fun appearedLines(envelope: JsonObject): List<String> {
    val added = (envelope["changes"] as? JsonObject)?.get("added") as? JsonArray ?: return emptyList()
    return added.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.substringAfter(' ')?.trim()?.takeIf(String::isNotEmpty) }
        .take(APPEARED_MAX)
}

private const val APPEARED_MAX = 4

/**
 * The steps a workflow can replay on its own, in order: opened apps, controls pressed or filled
 * by their words, scrolls. A press by node id is kept by what it pressed (its result's target).
 * A step that tapped a point, filled a field by node id, or did not take effect is left out.
 */
internal fun replayableActions(tools: List<UIMessagePart.Tool>): List<WorkflowAction> {
    val actions = mutableListOf<WorkflowAction>()
    for (tool in tools) {
        val keys = REPLAY_KEYS[tool.toolName] ?: continue
        if (tool.toolName !in ToolApprovalDefaults.RECORDED_GRANTABLE || tool.toolName == WAIT_ACTION_TOOL) continue
        val envelope = parseToolOutputContent(tool) as? JsonObject ?: continue
        val failed = (envelope["effect"] as? JsonPrimitive)?.contentOrNull == "failed" ||
            (envelope["success"] as? JsonPrimitive)?.booleanOrNull == false ||
            envelope["error"] != null
        if (failed) continue
        val input = tool.inputAsJson() as? JsonObject ?: continue
        // A node id names an element on one screen only; the click's target names it for good.
        val args = if (tool.toolName == "click_node" && input["by"] == null) clickByTarget(envelope) ?: input else input
        val kept = JsonObject(args.filterKeys { it in keys })
        val complete = when (tool.toolName) {
            "launch_app" -> kept["package_name"] != null
            "click_node", "set_text" -> kept["by"] != null && kept["value"] != null
            else -> kept["direction"] != null
        }
        if (!complete) continue
        val action = WorkflowAction(tool = tool.toolName, args = kept, timeoutSeconds = REPLAY_TIMEOUT_S)
        if (actions.lastOrNull()?.let { it.tool == action.tool && it.args == action.args } == true) continue
        if (actions.size >= WorkflowConstants.MAX_ACTIONS) break
        actions += action
    }
    return actions
}

/**
 * A click_node by node id as a selector a replay can use: the pressed element's words (else its
 * description, else its view id), its app, how long to wait for it, and its locator.
 */
private fun clickByTarget(envelope: JsonObject): JsonObject? {
    val target = envelope["target"] as? JsonObject ?: return null
    fun str(key: String) = (target[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val (by, value) = str("text")?.let { "text" to it }
        ?: str("description")?.let { "content_description" to it }
        ?: str("view_id")?.let { "view_id_resource_name" to it }
        ?: return null
    return buildJsonObject {
        put("by", by)
        put("value", value)
        str("package")?.let { put("package_name", it) }
        put("wait_ms", me.rerere.rikkahub.workflow.record.RecordedWorkflowCompiler.FIND_WAIT_MS)
        put("locator", JsonObject(target.filterKeys { it != "package" }))
    }
}

private val REPLAY_KEYS = mapOf(
    "launch_app" to setOf("package_name"),
    "click_node" to setOf("by", "value", "package_name", "nth", "match", "locator", "wait_ms"),
    "set_text" to setOf("by", "value", "text", "package_name", "nth", "match"),
    "scroll" to setOf("direction", "until_text", "max_scrolls"),
)

private const val REPLAY_TIMEOUT_S = 30

/**
 * A manual workflow of [actions]. Saving it after reading its steps is the owner's approval of
 * exactly that list, so it carries the same grant a recorded demonstration does.
 */
internal fun workflowFromTurn(name: String, actions: List<WorkflowAction>, assistantId: String?, nowMs: Long): WorkflowDefinition =
    WorkflowDefinition(
        id = kotlin.uuid.Uuid.random().toString(),
        name = name.take(WorkflowConstants.MAX_NAME_LENGTH),
        trigger = TriggerSpec.Manual,
        actions = actions,
        createdAtMs = nowMs,
        updatedAtMs = nowMs,
        authoringAssistantId = assistantId,
        recordedGrant = RecordedGrant(
            tools = actions.map { it.tool }.distinct(),
            actionsHash = recordedActionsHash(actions),
        ),
    )

/** The receipt line under a finished turn's steps; a tap opens each change. */
@Composable
internal fun PhoneReceiptLine(changed: List<ChangedStep>, tools: List<UIMessagePart.Tool>) {
    var open by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val error = MaterialTheme.colorScheme.error
    val unconfirmed = unconfirmedCount(changed)
    val failed = changed.count { it.effect == "failed" }
    val head = changed.take(RECEIPT_WORDS).joinToString(" · ") { it.words }
    val more = changed.size - RECEIPT_WORDS
    val moreLabel = if (more > 0) stringResource(R.string.receipt_more, more) else null
    val unconfirmedLabel = if (unconfirmed > 0) stringResource(R.string.receipt_unconfirmed, unconfirmed) else null
    val failedLabel = if (failed > 0) stringResource(R.string.receipt_failed, failed) else null
    val line = buildAnnotatedString {
        append(stringResource(R.string.receipt_changed, head))
        moreLabel?.let {
            append(" · ")
            append(it)
        }
        unconfirmedLabel?.let {
            append(" · ")
            append(it)
        }
        failedLabel?.let {
            append(" · ")
            withStyle(SpanStyle(color = error)) { append(it) }
        }
    }
    Text(
        text = line,
        style = MaterialTheme.typography.labelMedium,
        color = muted,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button) { open = true }
            .padding(vertical = 4.dp),
    )
    if (open) PhoneReceiptSheet(changed, tools, onDismiss = { open = false })
}

private const val RECEIPT_WORDS = 2

@Composable
private fun PhoneReceiptSheet(changed: List<ChangedStep>, tools: List<UIMessagePart.Tool>, onDismiss: () -> Unit) {
    val actions = remember(tools) { replayableActions(tools) }
    var confirmSave by remember { mutableStateOf(false) }
    val repository = koinInject<WorkflowRepository>()
    val nav = LocalNavController.current
    val toaster = LocalToaster.current
    val assistantId = LocalSettings.current.getCurrentAssistant().id.toString()
    val scope = rememberCoroutineScope()
    val savedLabel = stringResource(R.string.receipt_saved)
    val name = stringResource(
        R.string.receipt_workflow_name,
        android.text.format.DateUtils.formatDateTime(
            androidx.compose.ui.platform.LocalContext.current,
            System.currentTimeMillis(),
            android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME,
        ),
    )
    AppBottomSheet(onDismissRequest = onDismiss) {
        Text(
            text = stringResource(R.string.receipt_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(changed, key = { it.tool.toolCallId }) { step -> ChangedStepRow(step) }
        }
        if (actions.isNotEmpty()) {
            AppSecondaryButton(
                onClick = { confirmSave = true },
                modifier = Modifier.padding(start = 20.dp, bottom = 24.dp),
            ) {
                Text(stringResource(R.string.receipt_save_workflow))
            }
        }
    }
    AppConfirmDialog(
        show = confirmSave,
        title = pluralStringResource(R.plurals.receipt_save_title, actions.size, actions.size),
        confirmText = stringResource(R.string.save),
        dismissText = stringResource(R.string.cancel),
        onConfirm = {
            confirmSave = false
            val definition = workflowFromTurn(name, actions, assistantId, System.currentTimeMillis())
            scope.launch {
                runCatching { repository.upsert(definition) }
                    .onFailure { android.util.Log.w("PhoneReceipt", "saving the workflow failed", it) }
                    .onSuccess {
                        toaster.show(savedLabel)
                        onDismiss()
                        nav.navigate(Screen.WorkflowDetail(definition.id))
                    }
            }
        },
        onDismiss = { confirmSave = false },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.receipt_save_body))
            actions.forEachIndexed { i, action ->
                Text(
                    text = "${i + 1}. " + pastTense(approvalSentence(action.tool, action.args).text),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ChangedStepRow(step: ChangedStep) {
    val (dot, label) = when (step.effect) {
        "verified" -> Color(OverlayStyle.SAGE) to stringResource(R.string.receipt_verified)
        "failed" -> MaterialTheme.colorScheme.error to stringResource(R.string.effect_failed)
        "dispatched" -> Color(OverlayStyle.AMBER) to stringResource(R.string.effect_dispatched)
        else -> Color(OverlayStyle.AMBER) to stringResource(R.string.effect_unknown)
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Text(
                text = step.words,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (step.effect == "failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ApprovalCropImage(step.tool.toolCallId)
        if (step.appeared.isNotEmpty()) {
            Text(
                text = stringResource(R.string.receipt_appeared, step.appeared.joinToString(" · ")),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 18.dp),
            )
        }
    }
}
