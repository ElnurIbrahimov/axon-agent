package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.togetherWith
import me.rerere.hugeicons.stroke.ArrowRight01
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.isRefusal
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkahub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.components.ui.DotLoading
import me.rerere.rikkahub.ui.components.ui.FlatStepsMarkerSize
import me.rerere.rikkahub.ui.modifier.shimmer
import me.rerere.rikkahub.ui.theme.DefaultChatFonts
import me.rerere.rikkahub.ui.theme.LocalChatFonts
import me.rerere.rikkahub.ui.theme.appSurfaces

/** A sentence the model wrote between steps, shown small inside the folded steps block. */
@Composable
fun ChainOfThoughtScope.ChatMessageNarrationStep(text: String) {
    ChainOfThoughtStep(
        label = {
            // Written as Markdown like the sheet shows it: **bold** and `code` no longer show their marks.
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                MarkdownBlock(content = text.trim(), style = MaterialTheme.typography.bodySmall)
            }
        },
    )
}

/**
 * The one line that stands for a turn's steps: "Worked through 4 steps · list_jobs, news"
 * once done, "Working · list_jobs" with a pulse while the steps are still the newest thing
 * in the message. Blocked tools are counted in the error colour.
 */
@Composable
fun ChatMessageStepsSummary(steps: List<ThinkingStep>, working: Boolean) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.labelLarge
    val reducedMotion = me.rerere.rikkahub.ui.hooks.rememberReducedMotion()
    // The dot breathes while the steps are still running (read in the draw layer, no recompose).
    val pulse = if (working && !reducedMotion) {
        androidx.compose.animation.core.rememberInfiniteTransition(label = "stepsDot").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = androidx.compose.animation.core.infiniteRepeatable(
                androidx.compose.animation.core.tween(1100),
                androidx.compose.animation.core.RepeatMode.Reverse,
            ),
            label = "stepsDotPulse",
        )
    } else {
        null
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier
                .graphicsLayer {
                    val p = pulse?.value ?: 0.5f
                    val scale = if (pulse != null) 0.85f + 0.3f * p else 1f
                    scaleX = scale
                    scaleY = scale
                    alpha = if (pulse != null) 0.6f + 0.4f * p else 1f
                }
                .size(FlatStepsMarkerSize)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary)
        )
        // A new step's name slides in instead of swapping in place.
        androidx.compose.animation.AnimatedContent(
            targetState = stepsSummaryText(steps = steps, working = working),
            transitionSpec = {
                (androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(180)) { it / 2 } +
                    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180))) togetherWith
                    (androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(120)) { -it / 2 } +
                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)))
            },
            modifier = Modifier.weight(1f, fill = false),
            label = "stepsLine",
        ) { text ->
            Text(
                text = text,
                style = style,
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = if (working) Modifier.shimmer(isLoading = true) else Modifier,
            )
        }
        // It opens the steps: a small chevron says so.
        Icon(
            imageVector = HugeIcons.ArrowRight01,
            contentDescription = null,
            modifier = Modifier.size(14.dp),
            tint = muted.copy(alpha = 0.4f),
        )
    }
}

/** The summary line's words; the steps sheet takes them as its title. */
@Composable
internal fun stepsSummaryText(steps: List<ThinkingStep>, working: Boolean): AnnotatedString {
    if (working) {
        val current = when (val last = steps.lastOrNull()) {
            is ThinkingStep.ToolStep -> humanToolName(last.tool.toolName)
            is ThinkingStep.ServerToolStep -> humanToolName(last.tool.toolName)
            is ThinkingStep.NarrationStep -> last.text.text.trim().lineSequence().firstOrNull().orEmpty()
            // The live thinking: its newest finished sentence, so a later step never reads frozen.
            is ThinkingStep.ReasoningStep, null -> steps.liveThought() ?: stringResource(R.string.chat_steps_thinking)
        }
        return AnnotatedString(stringResource(R.string.chat_steps_working, current))
    }
    val toolNames = steps.mapNotNull {
        when (it) {
            is ThinkingStep.ToolStep -> humanToolName(it.tool.toolName)
            is ThinkingStep.ServerToolStep -> humanToolName(it.tool.toolName)
            else -> null
        }
    }.distinct()
    val stepCount = steps.count { it !is ThinkingStep.NarrationStep }
    val blocked = steps.count {
        it is ThinkingStep.ToolStep && (it.tool.approvalState as? ToolApprovalState.Denied)?.isRefusal == true
    }
    val worked = pluralStringResource(R.plurals.chat_steps_worked, stepCount, stepCount)
    val blockedLabel = if (blocked > 0) stringResource(R.string.chat_steps_blocked, blocked) else null
    val errorColor = MaterialTheme.colorScheme.error
    return buildAnnotatedString {
        append(worked)
        blockedLabel?.let {
            append(" · ")
            withStyle(SpanStyle(color = errorColor)) { append(it) }
        }
        if (toolNames.isNotEmpty()) {
            append(" · ")
            append(toolNames.take(3).joinToString(", "))
            if (toolNames.size > 3) append(", …")
        }
    }
}

/**
 * A turn's steps under one summary line; a tap opens them in a sheet. A step waiting for an
 * approval holds them open here instead, under the reply, and closes the sheet: the question is
 * never only in the sheet.
 */
@Composable
fun ChatMessageStepsBlock(
    steps: List<ThinkingStep>,
    working: Boolean,
    modifier: Modifier = Modifier,
    loading: Boolean = working,
    generationActive: Boolean = loading,
    onRerunTool: (suspend (toolCallId: String) -> ChatService.RerunToolResult)? = null,
    onClickCitation: ((String) -> Unit)? = null,
    inlineStep: @Composable ChainOfThoughtScope.(ThinkingStep) -> Unit,
) {
    val hasPendingApproval = steps.any {
        it is ThinkingStep.ToolStep && it.tool.approvalState is ToolApprovalState.Pending
    }
    var showSheet by remember { mutableStateOf(false) }
    LaunchedEffect(hasPendingApproval) {
        if (hasPendingApproval) showSheet = false
    }
    // One column: the caller's slot (ThinkingBlockMorph's AnimatedContent) is a Box, and two
    // loose children there drew the receipt line on top of the summary line.
    Column(modifier = modifier) {
        ChainOfThought(
            steps = steps,
            forceExpanded = hasPendingApproval,
            header = { _ -> ChatMessageStepsSummary(steps = steps, working = working) },
            onHeaderClick = { showSheet = true },
            content = inlineStep,
        )
        // U4 - what the turn changed, in one quiet line under its steps; a tap shows each change.
        if (!working) {
            val tools = remember(steps) { steps.mapNotNull { (it as? ThinkingStep.ToolStep)?.tool } }
            val changed = remember(tools) { changedSteps(tools) }
            if (changed.isNotEmpty()) PhoneReceiptLine(changed, tools)
        }
    }
    if (showSheet) {
        ChatMessageStepsSheet(
            steps = steps,
            working = working,
            loading = loading,
            generationActive = generationActive,
            onRerunTool = onRerunTool,
            onClickCitation = onClickCitation,
            onDismissRequest = { showSheet = false },
        )
    }
}

/**
 * The steps as a timeline: a thought, or a sentence between steps, is a dot and serif text; a
 * tool is its icon in a small square, a bold title and one grey detail line, and a tap opens
 * the same call sheet as the inline step. It reads the live steps, so it keeps up with a turn
 * that is still running.
 */
@Composable
internal fun ChatMessageStepsSheet(
    steps: List<ThinkingStep>,
    working: Boolean,
    loading: Boolean,
    generationActive: Boolean,
    onRerunTool: (suspend (toolCallId: String) -> ChatService.RerunToolResult)?,
    onClickCitation: ((String) -> Unit)?,
    onDismissRequest: () -> Unit,
) {
    // An index into [steps]: a turn's steps only grow at the end.
    var openToolIndex by remember { mutableStateOf<Int?>(null) }
    val rows = steps.withIndex().filter { (_, step) ->
        when (step) {
            is ThinkingStep.ReasoningStep -> step.reasoning.reasoning.isNotBlank()
            is ThinkingStep.NarrationStep -> step.text.text.isNotBlank()
            else -> true
        }
    }
    AppBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 8.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = onDismissRequest) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.chat_steps_close),
                    tint = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                text = stepsSummaryText(steps = steps, working = working),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
        ) {
            itemsIndexed(rows) { row, (index, step) ->
                val first = row == 0
                val last = row == rows.lastIndex
                when (step) {
                    is ThinkingStep.ReasoningStep -> StepsSheetThoughtRow(step.reasoning.reasoning, first, last)
                    is ThinkingStep.NarrationStep -> StepsSheetThoughtRow(step.text.text, first, last)
                    is ThinkingStep.ToolStep -> {
                        val toolLoading = loading && !step.tool.isExecuted
                        val renderer = remember(step.tool.toolName) { ToolUIRegistry.resolve(step.tool.toolName) }
                        val context = rememberToolUIContext(step.tool, toolLoading, onClickCitation)
                        val denied = step.tool.approvalState as? ToolApprovalState.Denied
                        StepsSheetToolRow(
                            icon = renderer.icon(context),
                            loading = toolLoading,
                            title = renderer.title(context),
                            detail = if (denied != null) {
                                stringResource(deniedLabelRes(denied)) +
                                    if (denied.reason.isNotBlank()) ": ${denied.reason}" else ""
                            } else {
                                renderer.approvalDetail(context)
                            },
                            detailIsError = denied != null,
                            first = first,
                            last = last,
                            onClick = { openToolIndex = index },
                        )
                    }

                    is ThinkingStep.ServerToolStep -> StepsSheetToolRow(
                        icon = HugeIcons.Tools,
                        loading = !step.tool.isFinished,
                        title = stringResource(R.string.chat_message_tool_call_generic, step.tool.toolName),
                        detail = null,
                        detailIsError = false,
                        first = first,
                        last = last,
                        onClick = null,
                    )
                }
            }
        }
    }
    val openTool = openToolIndex?.let { (steps.getOrNull(it) as? ThinkingStep.ToolStep)?.tool }
    if (openTool != null) {
        val toolLoading = loading && !openTool.isExecuted
        val renderer = remember(openTool.toolName) { ToolUIRegistry.resolve(openTool.toolName) }
        ToolCallSheet(
            tool = openTool,
            renderer = renderer,
            context = rememberToolUIContext(openTool, toolLoading, onClickCitation),
            generationActive = generationActive,
            onRerunTool = onRerunTool,
            onDismissRequest = { openToolIndex = null },
        )
    }
}

@Composable
private fun rememberToolUIContext(
    tool: UIMessagePart.Tool,
    loading: Boolean,
    onClickCitation: ((String) -> Unit)?,
): ToolUIContext = remember(tool, loading, onClickCitation) {
    ToolUIContext(
        tool = tool,
        arguments = tool.inputAsJson(),
        content = parseToolOutputContent(tool),
        loading = loading,
        onClickCitation = onClickCitation,
    )
}

private val SheetMarkerWidth = 28.dp
private val SheetRowPadding = 10.dp
private val SheetDotSize = 6.dp

/** A thought, or a sentence the model wrote between steps: a dot and the text in the reply face. */
@Composable
private fun StepsSheetThoughtRow(text: String, first: Boolean, last: Boolean) {
    val style = MaterialTheme.typography.bodyLarge.copy(
        fontFamily = (LocalChatFonts.current ?: DefaultChatFonts).reply,
        letterSpacing = 0.sp,
        color = MaterialTheme.colorScheme.onSurface,
    )
    val lineHeight = with(LocalDensity.current) {
        if (style.lineHeight.isSp) style.lineHeight.toDp() else 24.dp
    }
    StepsSheetRow(
        first = first,
        last = last,
        markerTop = (lineHeight - SheetDotSize) / 2,
        markerHeight = SheetDotSize,
        marker = {
            Box(
                modifier = Modifier
                    .testTag("steps_sheet_dot")
                    .size(SheetDotSize)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant)
            )
        },
    ) {
        MarkdownBlock(content = text.trim(), style = style)
    }
}

/** A tool: its icon in a small square, a bold title and one grey detail line. */
@Composable
private fun StepsSheetToolRow(
    icon: ImageVector,
    loading: Boolean,
    title: String,
    detail: String?,
    detailIsError: Boolean,
    first: Boolean,
    last: Boolean,
    onClick: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    StepsSheetRow(
        first = first,
        last = last,
        markerTop = 0.dp,
        markerHeight = SheetMarkerWidth,
        onClick = onClick,
        marker = {
            Box(
                modifier = Modifier
                    .testTag("steps_sheet_tool")
                    .size(SheetMarkerWidth)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.appSurfaces.raised),
                contentAlignment = Alignment.Center,
            ) {
                if (loading) {
                    DotLoading(size = 8.dp)
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
        },
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
            color = colors.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .padding(top = 2.dp)
                .shimmer(isLoading = loading),
        )
        if (!detail.isNullOrBlank()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = if (detailIsError) colors.error else colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * One timeline row: the marker in a [SheetMarkerWidth] column, a hairline to the rows above and
 * below with a small gap around the marker, the content beside it.
 */
@Composable
private fun StepsSheetRow(
    first: Boolean,
    last: Boolean,
    markerTop: Dp,
    markerHeight: Dp,
    marker: @Composable () -> Unit,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val lineColor = MaterialTheme.colorScheme.outlineVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                val x = SheetMarkerWidth.toPx() / 2
                val gap = 4.dp.toPx()
                val stroke = 1.dp.toPx()
                val top = (SheetRowPadding + markerTop).toPx()
                val bottom = top + markerHeight.toPx()
                if (!first) drawLine(lineColor, Offset(x, 0f), Offset(x, top - gap), stroke)
                if (!last) drawLine(lineColor, Offset(x, bottom + gap), Offset(x, size.height), stroke)
            }
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(MaterialTheme.shapes.small)
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(vertical = SheetRowPadding),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .width(SheetMarkerWidth)
                .padding(top = markerTop),
            contentAlignment = Alignment.TopCenter,
        ) {
            marker()
        }
        Column(modifier = Modifier.weight(1f), content = content)
    }
}

/**
 * A small pill under a reply that opens what the reply drew on (sources, memories,
 * citations). These were full-size text buttons, each on its own line.
 */
@Composable
internal fun MessageMetaChip(
    icon: ImageVector,
    text: String,
    onClick: () -> Unit,
    /** Drawn instead of [icon] (the Sources chip shows the first sites' icons). */
    leading: (@Composable () -> Unit)? = null,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.appSurfaces.raised,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (leading != null) {
                leading()
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(text = text, style = MaterialTheme.typography.labelMedium)
        }
    }
}
