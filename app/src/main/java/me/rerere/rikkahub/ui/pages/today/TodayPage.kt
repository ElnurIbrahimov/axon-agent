package me.rerere.rikkahub.ui.pages.today

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.dokar.sonner.ToastType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Refresh
import me.rerere.hugeicons.stroke.Robot01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.AppSpacing
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.ai.memory.JournalEntry
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.timeline.TimelineEvent
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.AppStrikeText
import me.rerere.rikkahub.ui.components.ui.NamedGreeting
import me.rerere.rikkahub.ui.components.ui.appItemMotion
import me.rerere.rikkahub.ui.components.ui.humanDay
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.backup.tabs.SafeBackupPassphraseTestDialog
import me.rerere.rikkahub.ui.pages.commitments.dueLabel
import me.rerere.rikkahub.ui.pages.runs.agentRunDestination
import me.rerere.rikkahub.ui.pages.runs.agentRunKindLabel
import me.rerere.rikkahub.ui.pages.runs.agentRunLabel
import me.rerere.rikkahub.ui.pages.runs.agentRunStatusLabel
import me.rerere.rikkahub.ui.pages.timeline.openTarget
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

/** The Today tab's refresh button. */
@Composable
internal fun TodayRefreshAction(vm: TodayVM = koinViewModel()) {
    IconButton(onClick = { vm.refresh() }) {
        Icon(HugeIcons.Refresh, contentDescription = stringResource(R.string.today_refresh))
    }
}

/** How long "Noted" stays after an answer before it folds away. */
private const val NOTED_MS = 1800L

/**
 * Today as a front page: the date and a serif greeting, three status chips (due, running,
 * learned today) instead of empty sections, the backup right under them only when something is
 * wrong, then what waits, the memory cards, what is due and running, and today so far. "Running"
 * and "Today so far" open the hub's other tabs ([onTab]); Due and Calls open their own pages.
 */
@Composable
internal fun TodayBody(padding: PaddingValues, onTab: (HubTab) -> Unit, vm: TodayVM = koinViewModel()) {
    val due by vm.due.collectAsStateWithLifecycle()
    val stillOpen by vm.stillOpen.collectAsStateWithLifecycle()
    val agenda by vm.agenda.collectAsStateWithLifecycle()
    val weather by vm.weather.collectAsStateWithLifecycle()
    val calls by vm.calls.collectAsStateWithLifecycle()
    val running by vm.running.collectAsStateWithLifecycle()
    val events by vm.events.collectAsStateWithLifecycle()
    val backup by vm.backup.collectAsStateWithLifecycle()
    val reviewDue by vm.reviewDue.collectAsStateWithLifecycle()
    val rooms by vm.rooms.collectAsStateWithLifecycle()
    val followUps by vm.followUps.collectAsStateWithLifecycle()
    val yesterday by vm.yesterday.collectAsStateWithLifecycle()
    val askFewer by vm.askFewer.collectAsStateWithLifecycle()
    val waiting by vm.waiting.collectAsStateWithLifecycle()
    val cards by vm.cards.collectAsStateWithLifecycle()
    val idea by vm.idea.collectAsStateWithLifecycle()
    val passphraseCheckDue by vm.passphraseCheckDue.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refresh() }
    val nav = LocalNavController.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    var showPassphraseCheck by remember { mutableStateOf(false) }
    val passphraseRight = stringResource(R.string.safe_backup_passphrase_test_ok)
    val passphraseWrong = stringResource(R.string.safe_backup_passphrase_test_wrong)
    val passphraseUnreadable = stringResource(R.string.safe_backup_check_unreadable)
    val settings = LocalSettings.current
    val assistantId = settings.getCurrentAssistant().id.toString()
    val name = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) }
    val locale = LocalConfiguration.current.locales[0]
    val day = LocalDate.now()
    val dateLine = remember(locale, day) { frontPageDate(day, locale) }
    val status = todayStatus(due, running, events, System.currentTimeMillis())

    // "Noted" after an answer, then it folds away.
    var answers by remember { mutableIntStateOf(0) }
    var noted by remember { mutableStateOf(false) }
    LaunchedEffect(answers) {
        if (answers == 0) return@LaunchedEffect
        noted = true
        delay(NOTED_MS)
        noted = false
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = padding + PaddingValues(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "front") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = AppSpacing.l, end = AppSpacing.l, top = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = dateLine,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                NamedGreeting(
                    name = name,
                    style = MaterialTheme.typography.headlineLarge,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        item(key = "status") {
            StatusChips(
                status = status,
                onDue = { nav.navigate(Screen.Commitments) },
                onRunning = { onTab(HubTab.Runs) },
                onLearned = { onTab(HubTab.Timeline) },
                modifier = appItemMotion(),
            )
        }

        // A backup that needs a word comes right under the chips: a lost phone with no good
        // copy loses everything, so it must not sit below the rest of the day.
        backup?.let { state ->
            backupIssue(state, System.currentTimeMillis())?.let { issue ->
                item(key = "backup-warning") {
                    BackupWarning(
                        issue = issue,
                        state = state,
                        onOpen = { nav.navigate(Screen.Backup) },
                        modifier = appItemMotion(),
                    )
                }
            }
        }

        // U1 - what waits on the owner comes first, answerable here.
        if (waiting.isNotEmpty()) {
            item(key = "h-waiting") {
                AppSectionHeader(text = stringResource(R.string.waiting_on_you_title), modifier = appItemMotion())
            }
            items(waiting, key = { "w-" + it.conversationId }) { item ->
                me.rerere.rikkahub.ui.components.waiting.WaitingCard(
                    item = item,
                    onOpen = { id -> me.rerere.rikkahub.utils.navigateToChatPage(nav, id) },
                    modifier = appItemMotion(),
                )
            }
        }

        // Once a month: does he still know the backup passphrase? A forgotten one shows up here,
        // while this phone can still make a copy under a new one, not after a reinstall.
        if (passphraseCheckDue) {
            item(key = "passphrase-check") {
                PassphraseCheckRow(onCheck = { showPassphraseCheck = true }, modifier = appItemMotion())
            }
        }

        // Memory plan Batch 2 - the swipe deck and the other memory cards, at most once a day each.
        memoryCards(
            cards = cards,
            askFewer = askFewer,
            vm = vm,
            noted = noted,
            onAnswered = { answers++ },
            onOpenKnowsYou = { nav.navigate(Screen.KnowsYou) },
            onDepends = { text -> me.rerere.rikkahub.utils.navigateToChatPage(nav, initText = text) },
        )

        if (reviewDue) {
            item(key = "memory-review") {
                AppCard(
                    modifier = appItemMotion().fillMaxWidth(),
                    onClick = { nav.navigate(Screen.MemoryReview) },
                    contentPadding = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(stringResource(R.string.memory_review_week_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = stringResource(R.string.memory_review_week_prompt),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        // M7c - yesterday's page: what happened and what it left open, one tap each.
        yesterday?.let { card ->
            item(key = "yesterday") {
                YesterdayCardView(
                    card = card,
                    onToDo = vm::loopToCommitment,
                    onDismiss = vm::dismissLoop,
                    onOpen = { nav.navigate(Screen.Journal) },
                    modifier = appItemMotion(),
                )
            }
            if (me.rerere.rikkahub.data.brief.ProactiveFeedback.YESTERDAY in askFewer) {
                item(key = "fewer-yesterday") {
                    FewerRow(
                        onDecide = { vm.decideFewer(me.rerere.rikkahub.data.brief.ProactiveFeedback.YESTERDAY, it) },
                        modifier = appItemMotion(),
                    )
                }
            }
        }
        // Memory plan Batch 3 - a paper that may revive one of his ideas, at most once a day.
        ideaRevivalCard(
            card = idea,
            askFewer = askFewer,
            vm = vm,
            onOpenReport = { runId -> nav.navigate(Screen.ResearchReport(runId)) },
        )

        // M7b - one gentle question after a dated event has passed.
        if (followUps.isNotEmpty()) {
            item(key = "h-followups") {
                AppSectionHeader(text = stringResource(R.string.today_followup_title), modifier = appItemMotion())
            }
            if (me.rerere.rikkahub.data.brief.ProactiveFeedback.FOLLOW_UPS in askFewer) {
                item(key = "fewer-followups") {
                    FewerRow(
                        onDecide = { vm.decideFewer(me.rerere.rikkahub.data.brief.ProactiveFeedback.FOLLOW_UPS, it) },
                        modifier = appItemMotion(),
                    )
                }
            }
            items(followUps, key = { "f-" + it.id }) { memory ->
                val prefill = stringResource(R.string.today_followup_prefill, memory.content)
                FollowUpRow(
                    text = memory.content,
                    onTell = {
                        vm.followedUp(memory.id)
                        me.rerere.rikkahub.utils.navigateToChatPage(nav, initText = prefill)
                    },
                    onSkip = { vm.followedUp(memory.id) },
                    modifier = appItemMotion(),
                )
            }
        }

        if (calls.isNotEmpty()) {
            item(key = "h-calls") {
                AppSectionHeader(
                    text = stringResource(R.string.today_calls),
                    modifier = appItemMotion(),
                    trailing = { SeeAll(onClick = { nav.navigate(Screen.Journal) }) },
                )
            }
            items(calls, key = { "j-" + it.id }) { entry ->
                CallRow(entry, onOpen = { nav.navigate(Screen.Journal) }, modifier = appItemMotion())
            }
        }

        if (rooms.isNotEmpty()) {
            item(key = "h-rooms") {
                AppSectionHeader(text = stringResource(R.string.today_rooms), modifier = appItemMotion())
            }
            items(rooms, key = { "room-" + it.id }) { room ->
                AppCard(
                    modifier = appItemMotion().fillMaxWidth(),
                    onClick = { me.rerere.rikkahub.utils.navigateToChatPage(nav, kotlin.uuid.Uuid.parse(room.id)) },
                    contentPadding = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = room.title.ifBlank { stringResource(R.string.room_drawer_section) },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = room.minutes,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // T4 - today's calendar (a local query) and the brief's weather line; no calendar permission, no card.
        agenda?.let { events ->
            item(key = "h-agenda") {
                AppSectionHeader(text = stringResource(R.string.today_agenda), modifier = appItemMotion())
            }
            item(key = "agenda") {
                AgendaCard(events = events, weather = weather, modifier = appItemMotion())
            }
        }

        // Due and Running only when they hold something: the chips already say "nothing".
        val dueRows = due.orEmpty()
        if (dueRows.isNotEmpty()) {
            item(key = "h-due") {
                AppSectionHeader(
                    text = stringResource(R.string.today_due),
                    modifier = appItemMotion(),
                    trailing = { SeeAll(onClick = { nav.navigate(Screen.Commitments) }) },
                )
            }
            items(dueRows, key = { "c-" + it.id }) { row ->
                DueRow(
                    item = row,
                    onDone = { vm.markDone(row.id) },
                    onOpen = { nav.navigate(Screen.Commitments) },
                    modifier = appItemMotion(),
                )
            }
        }

        // T3 - the oldest loops with no date: without this they waited on the Commitments page.
        if (stillOpen.isNotEmpty()) {
            item(key = "h-still-open") {
                AppSectionHeader(
                    text = stringResource(R.string.today_still_open),
                    modifier = appItemMotion(),
                    trailing = { SeeAll(onClick = { nav.navigate(Screen.Commitments) }) },
                )
            }
            items(stillOpen, key = { "s-" + it.id }) { row ->
                StillOpenRow(
                    item = row,
                    onDone = { vm.markDone(row.id) },
                    onSnooze = { vm.snoozeTomorrow(row.id) },
                    onSetDate = { days -> vm.setDate(row.id, days) },
                    onOpen = { nav.navigate(Screen.Commitments) },
                    modifier = appItemMotion(),
                )
            }
        }

        if (running.isNotEmpty()) {
            item(key = "h-running") {
                AppSectionHeader(
                    text = stringResource(R.string.today_running),
                    modifier = appItemMotion(),
                    trailing = { SeeAll(onClick = { onTab(HubTab.Runs) }) },
                )
            }
            items(running, key = { "r-" + it.id }) { run ->
                RunRow(run, onOpen = { agentRunDestination(run)?.let { nav.navigate(it) } }, modifier = appItemMotion())
            }
        }

        val todayEvents = events.orEmpty()
        if (todayEvents.isNotEmpty()) {
            item(key = "h-events") {
                AppSectionHeader(
                    text = stringResource(R.string.today_events),
                    modifier = appItemMotion(),
                    trailing = { SeeAll(onClick = { onTab(HubTab.Timeline) }) },
                )
            }
            item(key = "events") {
                TodaySoFarCard(
                    events = todayEvents,
                    onOpen = { event -> openTarget(nav, assistantId, event) },
                    modifier = appItemMotion(),
                )
            }
        }
    }

    if (showPassphraseCheck) {
        SafeBackupPassphraseTestDialog(
            onDismiss = { showPassphraseCheck = false },
            onCheck = { candidate ->
                showPassphraseCheck = false
                scope.launch {
                    when (vm.checkSafeBackupPassphrase(candidate)) {
                        true -> toaster.show(passphraseRight, type = ToastType.Success)
                        // Wrong: the Backup page is where a new passphrase is set.
                        false -> {
                            toaster.show(passphraseWrong, type = ToastType.Error)
                            nav.navigate(Screen.Backup)
                        }
                        // The saved passphrase cannot be opened right now: neither right nor wrong.
                        null -> toaster.show(passphraseUnreadable, type = ToastType.Error)
                    }
                }
            },
        )
    }
}

/** The monthly passphrase check: one line and the same test the Backup page offers. */
@Composable
private fun PassphraseCheckRow(onCheck: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 6.dp)) {
        Column {
            Text(stringResource(R.string.safe_backup_check_today), style = MaterialTheme.typography.bodyLarge)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
                AppSecondaryButton(onClick = onCheck) {
                    Text(stringResource(R.string.safe_backup_passphrase_test))
                }
            }
        }
    }
}

@Composable
private fun SeeAll(onClick: () -> Unit) {
    AppQuietButton(onClick = onClick) { Text(stringResource(R.string.today_see_all)) }
}

/** [● 2 due] [◐ 1 running] [✦ 6 learned today]: the day in three taps. */
@Composable
private fun StatusChips(
    status: TodayStatus,
    onDue: () -> Unit,
    onRunning: () -> Unit,
    onLearned: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val surfaces = MaterialTheme.appSurfaces
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusChip(
            text = if (status.due > 0) {
                stringResource(R.string.today_chip_due, status.due)
            } else {
                stringResource(R.string.today_due_none)
            },
            dot = when {
                status.overdue -> colors.error
                status.due > 0 -> colors.primary
                else -> colors.outline
            },
            onClick = onDue,
        )
        StatusChip(
            text = if (status.running > 0) {
                stringResource(R.string.today_chip_running, status.running)
            } else {
                stringResource(R.string.today_running_none)
            },
            dot = if (status.running > 0) surfaces.success else colors.outline,
            onClick = onRunning,
        )
        if (status.learned > 0) {
            StatusChip(
                text = stringResource(R.string.today_chip_learned, status.learned),
                dot = surfaces.onAccentContainer,
                onClick = onLearned,
            )
        }
    }
}

@Composable
private fun StatusChip(text: String, dot: Color, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(MaterialTheme.appSurfaces.raised)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dot),
        )
        Text(text = text, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A due commitment: the round check fills, the text is struck through, and the row folds away. */
@Composable
private fun DueRow(item: CommitmentEntity, onDone: () -> Unit, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    var done by remember(item.id) { mutableStateOf(false) }
    AppCard(
        modifier = modifier.fillMaxWidth(),
        onClick = onOpen,
        contentPadding = PaddingValues(start = 4.dp, end = 16.dp, top = 2.dp, bottom = 2.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            AppCheck(
                checked = done,
                onCheckedChange = { checked ->
                    if (checked && !done) {
                        done = true
                        onDone()
                    }
                },
            )
            Column(modifier = Modifier.weight(1f).padding(vertical = 10.dp)) {
                AppStrikeText(text = item.text, struck = done, style = MaterialTheme.typography.bodyLarge)
                item.dueAt?.let { dueAt ->
                    Text(
                        text = dueLabel(dueAt),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (dueAt < System.currentTimeMillis()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}

/** M5 - shown on five days with no answer: one quiet question, and its answer sticks. */
@Composable
internal fun FewerRow(onDecide: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth().padding(start = AppSpacing.l), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.today_fewer_question),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        AppQuietButton(onClick = { onDecide(false) }) { Text(stringResource(R.string.today_fewer_keep)) }
        AppQuietButton(onClick = { onDecide(true) }, accent = true) { Text(stringResource(R.string.today_fewer_yes)) }
    }
}

@Composable
private fun YesterdayCardView(
    card: YesterdayCard,
    onToDo: (String) -> Unit,
    onDismiss: (String) -> Unit,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth(), onClick = onOpen, contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.today_yesterday),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = humanDay(card.date),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (card.summary.isNotBlank()) {
                Text(
                    card.summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (card.openLoops.isNotEmpty()) {
                Text(stringResource(R.string.today_yesterday_open), style = MaterialTheme.typography.labelLarge)
                card.openLoops.forEach { loop ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(loop, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        AppQuietButton(onClick = { onDismiss(loop) }) {
                            Text(stringResource(R.string.today_yesterday_dismiss))
                        }
                        AppQuietButton(onClick = { onToDo(loop) }, accent = true) {
                            Text(stringResource(R.string.today_yesterday_todo))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FollowUpRow(text: String, onTell: () -> Unit, onSkip: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 6.dp)) {
        Column {
            Text(text, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)) {
                AppQuietButton(onClick = onSkip) {
                    Text(stringResource(R.string.today_followup_skip))
                }
                AppSecondaryButton(onClick = onTell) {
                    Text(stringResource(R.string.today_followup_tell))
                }
            }
        }
    }
}

@Composable
private fun CallRow(entry: JournalEntry, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), onClick = onOpen, contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.statement, style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(
                text = stringResource(R.string.journal_check_on, humanDay(entry.checkBy)),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun RunRow(run: AgentRun, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth(), onClick = onOpen, contentPadding = PaddingValues(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                imageVector = HugeIcons.Robot01,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = MaterialTheme.appSurfaces.success,
            )
            Column(modifier = Modifier.weight(1f)) {
                val kind = agentRunKindLabel(run.kind)
                Text(
                    text = agentRunLabel(run) ?: kind,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = kind + " · " + agentRunStatusLabel(run.status),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private val clockTime: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** "Today so far" as one card with hairlines between rows and a dot per kind, not a stack of pills. */
@Composable
private fun TodaySoFarCard(events: List<TimelineEvent>, onOpen: (TimelineEvent) -> Unit, modifier: Modifier = Modifier) {
    val surfaces = MaterialTheme.appSurfaces
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(vertical = 4.dp)) {
        events.forEachIndexed { index, event ->
            if (index > 0) {
                HorizontalDivider(color = surfaces.hairline, modifier = Modifier.padding(start = 36.dp))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpen(event) }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(surfaces.iconTint(event.kind.ordinal).second),
                )
                Text(
                    text = event.title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = remember(event.timestampMs) {
                        Instant.ofEpochMilli(event.timestampMs).atZone(ZoneId.systemDefault()).format(clockTime)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The backup, only when something is wrong: a full-width warning row that opens Backup. */
@Composable
private fun BackupWarning(issue: BackupIssue, state: TodayBackup, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val now = System.currentTimeMillis()
    val text = when (issue) {
        BackupIssue.SAFE_OFF -> stringResource(R.string.today_backup_safe_off)
        BackupIssue.SAFE_FAILED -> stringResource(R.string.today_backup_safe_error, state.safeBackupError)
        BackupIssue.SAFE_STALE -> if (state.safeBackupLastMs <= 0L) {
            stringResource(R.string.safe_backup_never)
        } else {
            val days = ((now - state.safeBackupLastMs) / DateUtils.DAY_IN_MILLIS).toInt()
            pluralStringResource(R.plurals.safe_backup_notification_stale, days, days)
        }
        BackupIssue.OFF_PHONE_STALE -> if (state.offPhoneLastMs <= 0L) {
            stringResource(R.string.offphone_today_never)
        } else {
            val days = ((now - state.offPhoneLastMs) / DateUtils.DAY_IN_MILLIS).toInt()
            pluralStringResource(R.plurals.offphone_today_stale, days, days)
        }
        BackupIssue.RESTORE_FAILED -> {
            val test = state.restoreTest
            stringResource(
                R.string.restore_test_failed_short,
                test?.let { DateUtils.getRelativeTimeSpanString(it.atMs, now, DateUtils.MINUTE_IN_MILLIS).toString() }.orEmpty(),
                test?.detail.orEmpty(),
            )
        }
    }
    val warning = MaterialTheme.appSurfaces.warning
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .background(warning.copy(alpha = 0.14f))
            .clickable(onClickLabel = stringResource(R.string.today_backup), onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(HugeIcons.Alert01, contentDescription = null, tint = warning, modifier = Modifier.size(20.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Icon(
            HugeIcons.ArrowRight01,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}
