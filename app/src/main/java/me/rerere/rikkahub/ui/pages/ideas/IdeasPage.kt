package me.rerere.rikkahub.ui.pages.ideas

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowTurnBackward
import me.rerere.hugeicons.stroke.BubbleChat
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.EyeOff
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Pause
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.memory.ideas.IdeaView
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppSheetItem
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.components.ui.fadingEdges
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.SourceSerifText
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalString
import org.koin.androidx.compose.koinViewModel

/** How far a return to an idea sits in from its first time; the thread runs down the middle of it. */
private val ReturnIndent = 20.dp

/** The gap between cards, which a thread crosses to reach the card above. */
private val CardGap = 8.dp

/** Where a return's dot sits: level with the first line of its idea. */
private val ThreadDotY = 24.dp

/**
 * Memory plan Batch 3 - Ideas: where each idea stands, where it came from, what would revive it,
 * and the papers that may have. Tap an idea for Park, Drop, Revive, Realized and Watch. Each idea
 * reads in the serif with its lifecycle mark; a return hangs off its first time on a thin thread.
 */
@Composable
fun IdeasPage(vm: IdeasVM = koinViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val nav = LocalNavController.current
    val reducedMotion = rememberReducedMotion()
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    var menuFor by remember { mutableStateOf<IdeaRow?>(null) }
    var parking by remember { mutableStateOf<IdeaView?>(null) }
    var dropping by remember { mutableStateOf<IdeaView?>(null) }

    val openOrigin: (IdeaOrigin) -> Unit = { origin ->
        when (origin.kind) {
            OriginKind.JOURNAL -> nav.navigate(Screen.Journal)
            OriginKind.CHAT, OriginKind.ROOM -> origin.conversationId?.let { nav.navigate(Screen.Chat(id = it)) }
        }
    }
    val openReport: (String) -> Unit = { runId -> nav.navigate(Screen.ResearchReport(runId)) }

    AppPage(title = stringResource(R.string.ideas_title)) { padding ->
        when {
            // The page keeps its shape while it loads instead of a spinner that jumps to content.
            state.loading -> SkeletonList(modifier = Modifier.padding(padding), rows = 4)

            state.isEmpty && !state.error -> EmptyState(
                icon = HugeIcons.Idea01,
                text = stringResource(R.string.ideas_empty),
                modifier = Modifier.padding(padding),
            )

            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding + PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(CardGap),
            ) {
                if (state.error) {
                    item(key = "error") { LoadFailed(onRetry = vm::load) }
                }
                if (!state.isEmpty) {
                    val selected = tabIndex.coerceIn(0, state.groups.lastIndex)
                    val group = state.groups[selected]
                    item(key = "filters") {
                        IdeaFilters(groups = state.groups, selected = selected, onSelect = { tabIndex = it })
                    }
                    if (group.rows.isEmpty()) {
                        item(key = "tab-none") {
                            Text(
                                text = stringResource(R.string.ideas_tab_none),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                            )
                        }
                    } else {
                        itemsIndexed(group.rows, key = { _, row -> "idea-" + row.idea.memoryId }) { index, row ->
                            IdeaCard(
                                row = row,
                                // The thread runs on while the next card is another return to the same idea.
                                threadBelow = row.depth > 0 && (group.rows.getOrNull(index + 1)?.depth ?: 0) > 0,
                                onOpen = { menuFor = row },
                                onOrigin = openOrigin,
                                onReport = openReport,
                                modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }

    menuFor?.let { row ->
        IdeaActionsSheet(
            row = row,
            onDismiss = { menuFor = null },
            onPark = {
                menuFor = null
                parking = row.idea
            },
            onAbandon = {
                menuFor = null
                dropping = row.idea
            },
            onRevive = {
                menuFor = null
                vm.revive(row.idea)
            },
            onRealized = {
                menuFor = null
                vm.markRealized(row.idea)
            },
            onWatch = { on ->
                menuFor = null
                if (on) vm.watch(row.idea) else vm.unwatch(row.idea)
            },
            onOpenChat = row.origin?.takeIf { it.kind != OriginKind.JOURNAL && it.conversationId != null }?.let { origin ->
                {
                    menuFor = null
                    openOrigin(origin)
                }
            },
        )
    }
    parking?.let { idea ->
        IdeaReasonSheet(
            title = stringResource(R.string.ideas_park_title),
            confirm = stringResource(R.string.ideas_action_park),
            askReviveIf = true,
            initialReviveIf = idea.reviveIf.orEmpty(),
            onConfirm = { why, reviveIf ->
                parking = null
                vm.park(idea, why, reviveIf)
            },
            onDismiss = { parking = null },
        )
    }
    dropping?.let { idea ->
        IdeaReasonSheet(
            title = stringResource(R.string.ideas_abandon_title),
            confirm = stringResource(R.string.ideas_action_abandon),
            askReviveIf = false,
            initialReviveIf = "",
            onConfirm = { why, _ ->
                dropping = null
                vm.abandon(idea, why)
            },
            onDismiss = { dropping = null },
        )
    }
}

private fun tabName(tab: IdeaTab): Int = when (tab) {
    IdeaTab.ACTIVE -> R.string.ideas_tab_active
    IdeaTab.PARKED -> R.string.ideas_tab_parked
    IdeaTab.ABANDONED -> R.string.ideas_tab_abandoned
    IdeaTab.REALIZED -> R.string.ideas_tab_realized
}

/** "3 Oct" this year, "3 Oct 2025" otherwise, in the phone's locale. */
private fun ideaDay(ms: Long): String {
    val day = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
    return day.toLocalString(includeYear = day.year != LocalDate.now().year)
}

@Composable
private fun LoadFailed(onRetry: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = stringResource(R.string.ideas_load_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        AppQuietButton(onClick = onRetry, accent = true) { Text(stringResource(R.string.retry_load)) }
    }
}

/**
 * The four lifecycles as filter chips with their counts: they scroll and fade at the edge instead
 * of four tabs squeezed until their labels are cut.
 */
@Composable
private fun IdeaFilters(
    groups: List<IdeaGroup>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scroll = rememberScrollState()
    val haptics = rememberAppHaptics()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .fadingEdges(scroll)
            .horizontalScroll(scroll),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        groups.forEachIndexed { index, group ->
            AppFilterChip(
                selected = index == selected,
                onClick = {
                    if (index != selected) {
                        haptics.tick()
                        onSelect(index)
                    }
                },
                leadingIcon = { LifecycleMark(tab = group.tab, contentDescription = null) },
                label = {
                    Text(
                        text = stringResource(R.string.ideas_tab_count, stringResource(tabName(group.tab)), group.count),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
            )
        }
    }
}

/**
 * Where an idea stands, drawn rather than typed so it is the same size in every font:
 * ● active (terracotta), ◌ parked (a dashed ring), ✕ dropped, ✓ realized (sage).
 * [contentDescription] null when a label beside it already says it.
 */
@Composable
private fun LifecycleMark(
    tab: IdeaTab,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
) {
    val colors = MaterialTheme.colorScheme
    val color = when (tab) {
        IdeaTab.ACTIVE -> colors.primary
        IdeaTab.PARKED -> colors.onSurfaceVariant
        IdeaTab.ABANDONED -> colors.outline
        IdeaTab.REALIZED -> MaterialTheme.appSurfaces.success
    }
    val described = contentDescription?.let { label -> Modifier.semantics { this.contentDescription = label } } ?: Modifier
    Canvas(modifier = modifier.size(size).then(described)) {
        val s = this.size.minDimension
        val c = center
        val stroke = s * 0.13f
        when (tab) {
            IdeaTab.ACTIVE -> drawCircle(color = color, radius = s * 0.34f, center = c)
            IdeaTab.PARKED -> drawCircle(
                color = color,
                radius = s * 0.36f,
                center = c,
                style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(s * 0.16f, s * 0.12f))),
            )
            IdeaTab.ABANDONED -> {
                val d = s * 0.28f
                drawLine(color, Offset(c.x - d, c.y - d), Offset(c.x + d, c.y + d), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(color, Offset(c.x - d, c.y + d), Offset(c.x + d, c.y - d), strokeWidth = stroke, cap = StrokeCap.Round)
            }
            IdeaTab.REALIZED -> {
                val tick = Path().apply {
                    moveTo(s * 0.2f, s * 0.52f)
                    lineTo(s * 0.42f, s * 0.73f)
                    lineTo(s * 0.8f, s * 0.3f)
                }
                drawPath(tick, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

/** An idea reads like his own words: the reading serif, a size up from the old 14sp sans. */
@Composable
private fun ideaTextStyle(): TextStyle = MaterialTheme.typography.bodyLarge.copy(
    fontFamily = SourceSerifText,
    fontSize = 17.sp,
    lineHeight = 25.sp,
)

/**
 * One idea. A return ([IdeaRow.depth] 1) sits in from its first time, hung on a thin thread with
 * a dot level with its words; [threadBelow] carries the thread on to the next return.
 */
@Composable
private fun IdeaCard(
    row: IdeaRow,
    threadBelow: Boolean,
    onOpen: () -> Unit,
    onOrigin: (IdeaOrigin) -> Unit,
    onReport: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val idea = row.idea
    val isReturn = row.depth > 0
    val threadColor = MaterialTheme.colorScheme.outline
    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (isReturn) {
                    Modifier.drawBehind {
                        val x = ReturnIndent.toPx() / 2f
                        val dotY = ThreadDotY.toPx()
                        // Up through the gap to the card above, which is this idea's first time or an earlier return.
                        val top = -(CardGap + 2.dp).toPx()
                        val bottom = if (threadBelow) size.height else dotY
                        drawLine(threadColor, Offset(x, top), Offset(x, bottom), strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round)
                        drawCircle(threadColor, radius = 3.5.dp.toPx(), center = Offset(x, dotY))
                    }
                } else {
                    Modifier
                },
            )
            .padding(start = if (isReturn) ReturnIndent else 0.dp),
    ) {
        AppCard(
            onClick = onOpen,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Each card carries where it stands; a line lives in the tab of its newest turn.
                LifecycleMark(
                    tab = IdeaTab.of(idea.status),
                    contentDescription = stringResource(tabName(IdeaTab.of(idea.status))),
                    modifier = Modifier.padding(top = 6.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(idea.text, style = ideaTextStyle(), color = MaterialTheme.colorScheme.onSurface)
                    OriginLine(row = row, onOrigin = onOrigin)
                    idea.statusReason?.takeIf { it.isNotBlank() }?.let { reason ->
                        Text(
                            text = stringResource(R.string.ideas_why, reason),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    row.reviveIf?.let { condition ->
                        Text(
                            text = stringResource(R.string.ideas_revive_if, condition),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (row.watching) {
                        Tag(type = TagType.SUCCESS) { Text(stringResource(R.string.ideas_watching)) }
                    }
                    row.hits.forEach { hit ->
                        AppQuietButton(
                            onClick = { onReport(hit.runId) },
                            accent = true,
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.ideas_revival_hit, ideaDay(hit.atMs), hit.line),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Its first time: where it came from ("From a chat on 3 Oct"). A return: "You came back to this
 * on 20 Nov". Either opens the chat (or the journal) when there is one to open.
 */
@Composable
private fun OriginLine(row: IdeaRow, onOrigin: (IdeaOrigin) -> Unit) {
    val origin = row.origin
    val text = when {
        row.depth > 0 -> stringResource(R.string.ideas_came_back, ideaDay(row.idea.createdAt))
        origin == null -> return
        origin.kind == OriginKind.JOURNAL -> stringResource(R.string.ideas_origin_journal)
        origin.kind == OriginKind.ROOM -> stringResource(R.string.ideas_origin_room)
        else -> stringResource(R.string.ideas_origin_chat, ideaDay(origin.atMs))
    }
    val target = origin?.takeIf { it.kind == OriginKind.JOURNAL || it.conversationId != null }
    if (target != null) {
        AppQuietButton(onClick = { onOrigin(target) }, accent = true, contentPadding = PaddingValues(0.dp)) {
            Text(text = text, style = MaterialTheme.typography.labelMedium)
        }
    } else {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** What he can do with one idea; each choice closes the sheet. [onOpenChat] null = no chat to open. */
@Composable
private fun IdeaActionsSheet(
    row: IdeaRow,
    onDismiss: () -> Unit,
    onPark: () -> Unit,
    onAbandon: () -> Unit,
    onRevive: () -> Unit,
    onRealized: () -> Unit,
    onWatch: (Boolean) -> Unit,
    onOpenChat: (() -> Unit)?,
) {
    val tab = IdeaTab.of(row.idea.status)
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LifecycleMark(tab = tab, contentDescription = stringResource(tabName(tab)), modifier = Modifier.padding(top = 6.dp))
                Text(
                    text = row.idea.text,
                    style = ideaTextStyle(),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (tab != IdeaTab.PARKED) {
                AppSheetItem(text = stringResource(R.string.ideas_action_park), icon = HugeIcons.Pause, onClick = onPark)
            }
            if (tab != IdeaTab.ABANDONED) {
                AppSheetItem(text = stringResource(R.string.ideas_action_abandon), icon = HugeIcons.Cancel01, onClick = onAbandon)
            }
            if (tab != IdeaTab.ACTIVE) {
                AppSheetItem(text = stringResource(R.string.ideas_action_revive), icon = HugeIcons.ArrowTurnBackward, onClick = onRevive)
            }
            if (tab != IdeaTab.REALIZED) {
                AppSheetItem(
                    text = stringResource(R.string.ideas_action_realized),
                    icon = HugeIcons.CheckmarkCircle02,
                    onClick = onRealized,
                )
            }
            if (row.canWatch) {
                if (row.watching) {
                    AppSheetItem(text = stringResource(R.string.ideas_action_unwatch), icon = HugeIcons.EyeOff, onClick = { onWatch(false) })
                } else {
                    AppSheetItem(text = stringResource(R.string.ideas_action_watch), icon = HugeIcons.Eye, onClick = { onWatch(true) })
                }
            }
            onOpenChat?.let { open ->
                AppSheetItem(text = stringResource(R.string.ideas_action_open_chat), icon = HugeIcons.BubbleChat, onClick = open)
            }
        }
    }
}

/** Park asks why and what would make it viable; Drop asks only why. Blank answers are not saved. */
@Composable
private fun IdeaReasonSheet(
    title: String,
    confirm: String,
    askReviveIf: Boolean,
    initialReviveIf: String,
    onConfirm: (why: String, reviveIf: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var why by rememberSaveable { mutableStateOf("") }
    var reviveIf by rememberSaveable { mutableStateOf(initialReviveIf) }
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.headlineSmall)
            AppTextField(
                value = why,
                onValueChange = { why = it.take(REASON_MAX) },
                labelText = stringResource(R.string.ideas_ask_why),
                modifier = Modifier.fillMaxWidth(),
            )
            if (askReviveIf) {
                AppTextField(
                    value = reviveIf,
                    onValueChange = { reviveIf = it.take(REASON_MAX) },
                    labelText = stringResource(R.string.ideas_ask_revive_if),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppQuietButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                AppSecondaryButton(onClick = { onConfirm(why, reviveIf) }) { Text(confirm) }
            }
        }
    }
}

/** Long enough for a real reason, short enough to stay a line or two on the card. */
private const val REASON_MAX = 300
