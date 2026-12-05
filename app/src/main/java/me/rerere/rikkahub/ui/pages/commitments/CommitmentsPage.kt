package me.rerere.rikkahub.ui.pages.commitments

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Bolt
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.Hashtag
import me.rerere.hugeicons.stroke.ListTodo
import me.rerere.hugeicons.stroke.MapPin
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.SmartPhone01
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Wifi01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.commitments.CUE_VALUE_MAX_CHARS
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.commitments.LaunchableApp
import me.rerere.rikkahub.data.commitments.cueValueText
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.intentions.CueSpec
import me.rerere.rikkahub.data.intentions.CueStates
import me.rerere.rikkahub.data.intentions.CueTypes
import me.rerere.rikkahub.data.phone.PlaceVisits
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppCheck
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppFab
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSectionHeader
import me.rerere.rikkahub.ui.components.ui.AppSheetItem
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.components.ui.Monogram
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.plus
import me.rerere.rikkahub.utils.toLocalString
import org.koin.androidx.compose.koinViewModel

/**
 * SOTA plan 2.3 - the commitment ledger surface: due / open / closed groups, one-tap
 * done, snooze, drop, delete, and manual add. Rows are extracted automatically from
 * chat turns (gated like memory extraction) and can be curated here. Each cue chip shows its
 * situation: the person's monogram, the real app icon, a pin, Wi-Fi with a bolt, a calendar or a
 * hashtag; "Waiting" breathes as a sage dot and "Needs your OK" carries its own Arm.
 */
@Composable
fun CommitmentsPage(vm: CommitmentsVM = koinViewModel()) {
    val items by vm.state.collectAsStateWithLifecycle()
    val cues by vm.cues.collectAsStateWithLifecycle()
    val appIcons by vm.appIcons.collectAsStateWithLifecycle()
    val reducedMotion = rememberReducedMotion()
    var showAdd by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    // App cues show the app's own icon, read once per package off the main thread.
    val cuePackages = cues.values.mapNotNullTo(HashSet()) { cue -> cue.spec.pkg?.takeIf { cue.spec.type == CueTypes.APP } }
    LaunchedEffect(cuePackages) { vm.loadAppIcons(cuePackages) }

    AppPage(
        title = stringResource(R.string.commitments_title),
        actions = {
            IconButton(onClick = { showSettings = true }) {
                Icon(HugeIcons.Settings02, contentDescription = stringResource(R.string.commitments_settings_title))
            }
        },
        floatingActionButton = {
            AppFab(
                onClick = { showAdd = true },
                icon = HugeIcons.Add01,
                contentDescription = stringResource(R.string.commitments_add_title),
            )
        },
    ) { innerPadding ->
        // Null means the first emission has not arrived yet;
        // an empty seed used to paint "No commitments yet" for those frames.
        if (items == null) {
            SkeletonList(modifier = Modifier.padding(innerPadding))
        } else if (items!!.isEmpty()) {
            EmptyState(
                icon = HugeIcons.ListTodo,
                text = stringResource(R.string.commitments_empty),
                modifier = Modifier.padding(innerPadding),
            )
        } else {
            val ordered = items!!
            val open = ordered.filter {
                it.status == CommitmentStatus.OPEN || it.status == CommitmentStatus.SNOOZED
            }
            val due = open.filter { it.dueAt != null }.sortedBy { it.dueAt }
            val openNoDue = open.filter { it.dueAt == null }
            val closed = ordered
                .filter { it.status == CommitmentStatus.DONE || it.status == CommitmentStatus.DROPPED }
                .sortedByDescending { it.updatedAt }
                .take(30)
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = innerPadding + PaddingValues(top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val section: (String, Int, List<CommitmentEntity>) -> Unit = { key, title, rows ->
                    if (rows.isNotEmpty()) {
                        item(key = "header-$key") { AppSectionHeader(text = stringResource(title)) }
                        items(rows, key = { it.id }) { row ->
                            val cue = cues[row.id]
                            CommitmentRow(
                                item = row,
                                cue = cue,
                                appIcon = cue?.spec?.pkg?.let { appIcons[it] },
                                vm = vm,
                                modifier = if (reducedMotion) Modifier else Modifier.animateItem(),
                            )
                        }
                    }
                }
                section("due", R.string.commitments_section_due, due)
                section("open", R.string.commitments_section_open, openNoDue)
                section("closed", R.string.commitments_section_closed, closed)
            }
        }
    }

    if (showSettings) {
        CommitmentSettingsSheet(vm = vm, onDismiss = { showSettings = false })
    }

    if (showAdd) {
        val apps by vm.apps.collectAsStateWithLifecycle()
        val places by vm.places.collectAsStateWithLifecycle()
        AddCommitmentSheet(
            apps = apps,
            places = places,
            appIcons = appIcons,
            onOpenPicker = vm::loadCueTargets,
            onNeedIcons = vm::loadAppIcons,
            onDismiss = { showAdd = false },
            onAdd = { text, dueAt, cue ->
                vm.add(text, dueAt, cue)
                showAdd = false
            },
        )
    }
}

/** The ledger's two switches, behind the header's gear instead of above the list. */
@Composable
private fun CommitmentSettingsSheet(vm: CommitmentsVM, onDismiss: () -> Unit) {
    val extractionEnabled by vm.extractionEnabled.collectAsStateWithLifecycle()
    val nudgesEnabled by vm.nudgesEnabled.collectAsStateWithLifecycle()
    AppBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.commitments_settings_title), style = MaterialTheme.typography.headlineSmall)
            AppCardGroup {
                // The extraction toggle, decoupled from memory.
                row(
                    title = R.string.commitments_extraction_title,
                    subtitle = R.string.commitments_extraction_desc,
                    checked = extractionEnabled,
                    onCheckedChange = vm::setExtractionEnabled,
                )
                // Phase 8 - the nudge toggle lives where the ledger lives.
                row(
                    title = R.string.commitments_nudges_title,
                    subtitle = R.string.commitments_nudges_desc,
                    checked = nudgesEnabled,
                    onCheckedChange = vm::setNudgesEnabled,
                )
            }
        }
    }
}

@Composable
private fun CommitmentRow(
    item: CommitmentEntity,
    cue: CommitmentCue?,
    appIcon: ImageBitmap?,
    vm: CommitmentsVM,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    val done = item.status == CommitmentStatus.DONE
    val closed = done || item.status == CommitmentStatus.DROPPED
    AppCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 6.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppCheck(
                checked = done,
                onCheckedChange = { checked ->
                    if (checked) vm.markDone(item.id) else vm.reopen(item.id)
                },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = item.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (closed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    textDecoration = if (done) TextDecoration.LineThrough else null,
                )
                if (!closed && item.dueAt != null) {
                    Text(
                        text = dueLabel(item.dueAt),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (item.dueAt < System.currentTimeMillis()) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (cue != null) {
                    CueChip(
                        cue = cue,
                        appIcon = appIcon,
                        // Memory plan 3.3 - a cue the extractor found waits for his OK.
                        onArm = if (cue.state == CueStates.DRAFT && !closed) {
                            { vm.arm(item.id) }
                        } else {
                            null
                        },
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            Box {
                IconButton(
                    onClick = {
                        menu = true
                        vm.lookedAt(item.id)
                    },
                ) {
                    Icon(HugeIcons.MoreVertical, contentDescription = stringResource(R.string.accessibility_more_options))
                }
                AppDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (!closed) {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.commitments_snooze_day)) },
                            onClick = {
                                menu = false
                                vm.snoozeTomorrow(item.id)
                            },
                        )
                        AppMenuItem(
                            text = { Text(stringResource(R.string.commitments_drop)) },
                            onClick = {
                                menu = false
                                vm.drop(item.id)
                            },
                        )
                    } else {
                        AppMenuItem(
                            text = { Text(stringResource(R.string.commitments_reopen)) },
                            onClick = {
                                menu = false
                                vm.reopen(item.id)
                            },
                        )
                    }
                    AppMenuItem(
                        destructive = true,
                        text = { Text(stringResource(R.string.delete)) },
                        onClick = {
                            menu = false
                            vm.delete(item.id)
                        },
                    )
                }
            }
        }
    }
}

/** "Overdue · 3 Mar", "Due today", "Tomorrow" or "3 Mar" (the year only when it isn't this one). */
@Composable
internal fun dueLabel(dueAt: Long): String {
    val zone = ZoneId.systemDefault()
    val date = Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
    val today = LocalDate.now(zone)
    val day = date.toLocalString(includeYear = date.year != today.year)
    return when (dueWhen(date, today)) {
        DueWhen.OVERDUE -> stringResource(R.string.commitments_due_overdue) + " · " + day
        DueWhen.TODAY -> stringResource(R.string.commitments_due_today)
        DueWhen.TOMORROW -> stringResource(R.string.commitments_due_tomorrow)
        DueWhen.LATER -> day
    }
}

/**
 * The add sheet: what he promised, when it is due and, in the same sheet, the situation that
 * should bring it back ("When…"). One sheet, not a dialog with a sheet on top of it.
 */
@Composable
private fun AddCommitmentSheet(
    apps: List<LaunchableApp>?,
    places: List<KnownPlaceEntity>,
    appIcons: Map<String, ImageBitmap>,
    onOpenPicker: () -> Unit,
    onNeedIcons: (Collection<String>) -> Unit,
    onDismiss: () -> Unit,
    onAdd: (String, Long?, CueSpec?) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    // 0 = none, 1 = tomorrow, 7 = next week.
    var dueChoice by rememberSaveable { mutableIntStateOf(0) }
    // Memory plan 3.3 - the situation that should bring it back, picked in the "When…" step.
    var cue by remember { mutableStateOf<CueSpec?>(null) }
    var picking by remember { mutableStateOf(false) }
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        if (picking) {
            // Back steps out of "When…" to the form instead of closing the whole sheet.
            BackHandler { picking = false }
            CuePickerContent(
                apps = apps,
                places = places,
                appIcons = appIcons,
                onNeedIcons = onNeedIcons,
                onPick = {
                    cue = it
                    picking = false
                },
                onBack = { picking = false },
            )
        } else {
            AddCommitmentForm(
                text = text,
                onTextChange = { text = it },
                dueChoice = dueChoice,
                onDueChoice = { dueChoice = it },
                cue = cue,
                appIcons = appIcons,
                onWhen = {
                    onOpenPicker()
                    picking = true
                },
                onRemoveCue = { cue = null },
                onDismiss = onDismiss,
                onAdd = onAdd,
            )
        }
    }
}

@Composable
private fun AddCommitmentForm(
    text: String,
    onTextChange: (String) -> Unit,
    dueChoice: Int,
    onDueChoice: (Int) -> Unit,
    cue: CueSpec?,
    appIcons: Map<String, ImageBitmap>,
    onWhen: () -> Unit,
    onRemoveCue: () -> Unit,
    onDismiss: () -> Unit,
    onAdd: (String, Long?, CueSpec?) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp)
            .navigationBarsPadding()
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(stringResource(R.string.commitments_add_title), style = MaterialTheme.typography.headlineSmall)
        AppTextField(
            value = text,
            onValueChange = onTextChange,
            labelText = stringResource(R.string.commitments_add_hint),
            modifier = Modifier.fillMaxWidth(),
        )
        // Wraps instead of squeezing: in a narrow row "Next week" broke into "Ne / xt / we / ek".
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            listOf(
                0 to R.string.commitments_due_none,
                1 to R.string.commitments_due_tomorrow,
                7 to R.string.commitments_due_next_week,
            ).forEach { (days, label) ->
                AppFilterChip(
                    selected = dueChoice == days,
                    onClick = { onDueChoice(days) },
                    label = { Text(stringResource(label), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
        if (cue == null) {
            AppQuietButton(onClick = onWhen, accent = true) {
                Text(stringResource(R.string.commitments_cue_when))
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CueChip(
                    cue = CommitmentCue(state = CueStates.ARMED, spec = cue),
                    appIcon = cue.pkg?.let { appIcons[it] },
                    onArm = null,
                    showState = false,
                    modifier = Modifier.weight(1f, fill = false),
                )
                AppQuietButton(onClick = onRemoveCue) {
                    Text(stringResource(R.string.commitments_cue_remove))
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
            AppPrimaryButton(
                onClick = {
                    val due = when (dueChoice) {
                        1 -> CommitmentsVM.dueMs(1)
                        7 -> CommitmentsVM.dueMs(7)
                        else -> null
                    }
                    onAdd(text.trim(), due, cue)
                },
                enabled = text.isNotBlank(),
            ) {
                Text(stringResource(R.string.confirm))
            }
        }
    }
}

/** The cue types in the "When…" step, in the order he sees them. */
private val CUE_PICKER_TYPES = listOf(
    CueTypes.PERSON,
    CueTypes.APP,
    CueTypes.PLACE,
    CueTypes.WIFI_CHARGING,
    CueTypes.CALENDAR,
    CueTypes.TOPIC,
)

/** Most apps the picker lists at once; typing narrows them. */
private const val APP_PICKER_LIMIT = 40

/**
 * Memory plan 3.3 - the cue and where it stands. Its icon says what kind of moment it waits for;
 * "Waiting" is a softly breathing sage dot rather than a word; "Needs your OK" is an accent chip
 * that arms itself when tapped ([onArm]); a cue the phone can't watch for now is a warning.
 * [showState] false draws the bare cue (the add sheet's preview).
 */
@Composable
private fun CueChip(
    cue: CommitmentCue,
    appIcon: ImageBitmap?,
    onArm: (() -> Unit)?,
    modifier: Modifier = Modifier,
    showState: Boolean = true,
) {
    val surfaces = MaterialTheme.appSurfaces
    val colors = MaterialTheme.colorScheme
    val needsOk = showState && cue.state == CueStates.DRAFT
    val cantWatch = showState && cue.unavailable && cue.state == CueStates.ARMED
    val waiting = showState && cue.state == CueStates.ARMED && !cue.unavailable
    val container = when {
        needsOk -> surfaces.accentContainer
        cantWatch -> colors.tertiaryContainer
        else -> surfaces.raised
    }
    val content = when {
        needsOk -> surfaces.onAccentContainer
        cantWatch -> colors.onTertiaryContainer
        else -> colors.onSurfaceVariant
    }
    val stateText = if (cantWatch) stringResource(R.string.commitments_cue_state_unavailable) else cueStateLabel(cue.state)
    val label = cueLabel(cue.spec)
    val haptics = rememberAppHaptics()
    val armLabel = stringResource(R.string.commitments_cue_arm)
    Row(
        modifier = modifier
            .then(if (onArm != null) Modifier.minimumInteractiveComponentSize() else Modifier)
            .clip(CircleShape)
            .background(container)
            .then(
                if (onArm != null) {
                    Modifier.clickable(onClickLabel = armLabel, role = Role.Button) {
                        haptics.confirm()
                        onArm()
                    }
                } else {
                    Modifier
                },
            )
            .semantics { if (showState) stateDescription = stateText }
            .heightIn(min = 30.dp)
            .padding(start = 4.dp, end = if (onArm != null) 4.dp else 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CueIcon(spec = cue.spec, appIcon = appIcon, tint = content)
        Text(
            // A waiting cue says so with the dot; every other state is named.
            text = if (!showState || waiting) label else "$label · $stateText",
            style = MaterialTheme.typography.labelMedium,
            color = content,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (waiting) BreathingDot(modifier = Modifier.padding(end = 2.dp))
        if (onArm != null) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(colors.primary)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    text = armLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** What a cue waits for, at a glance: who, which app, where, home and charging, an event or a topic. */
@Composable
private fun CueIcon(spec: CueSpec, appIcon: ImageBitmap?, tint: Color) {
    when (spec.type) {
        CueTypes.PERSON -> Monogram(name = spec.person.orEmpty(), size = CueIconSize)
        CueTypes.APP -> if (appIcon != null) {
            Image(bitmap = appIcon, contentDescription = null, modifier = Modifier.size(CueIconSize))
        } else {
            GlyphDisc(HugeIcons.SmartPhone01, tint)
        }
        CueTypes.PLACE -> GlyphDisc(HugeIcons.MapPin, tint)
        CueTypes.WIFI_CHARGING -> Box(
            modifier = Modifier
                .size(CueIconSize)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                HugeIcons.Wifi01,
                contentDescription = null,
                tint = tint,
                modifier = Modifier
                    .size(13.dp)
                    .offset(x = (-2).dp, y = (-1).dp),
            )
            Icon(
                HugeIcons.Bolt,
                contentDescription = null,
                tint = tint,
                modifier = Modifier
                    .size(9.dp)
                    .align(Alignment.BottomEnd)
                    .offset(x = (-3).dp, y = (-3).dp),
            )
        }
        CueTypes.CALENDAR -> GlyphDisc(HugeIcons.Calendar03, tint)
        else -> GlyphDisc(HugeIcons.Hashtag, tint)
    }
}

private val CueIconSize = 22.dp

@Composable
private fun GlyphDisc(icon: ImageVector, tint: Color) {
    Box(
        modifier = Modifier
            .size(CueIconSize)
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.12f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(14.dp))
    }
}

/** "Waiting": a sage dot that slowly breathes; still when animations are off. */
@Composable
private fun BreathingDot(modifier: Modifier = Modifier) {
    val reducedMotion = rememberReducedMotion()
    val pulse = if (reducedMotion) {
        null
    } else {
        rememberInfiniteTransition(label = "cue-waiting").animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(durationMillis = 1600, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "cue-waiting-alpha",
        )
    }
    Box(
        modifier = modifier
            .size(8.dp)
            .graphicsLayer { alpha = pulse?.value ?: 1f }
            .clip(CircleShape)
            .background(MaterialTheme.appSurfaces.success),
    )
}

/** "when Ilqar writes", "when you open Gmail", "at Office", "home and charging", "before ‘standup’", "when we talk about budget". */
@Composable
private fun cueLabel(spec: CueSpec): String {
    val value = cueValueText(spec)
    return when (spec.type) {
        CueTypes.PERSON -> stringResource(R.string.commitments_cue_person, value)
        CueTypes.APP -> stringResource(R.string.commitments_cue_app, value)
        CueTypes.PLACE -> stringResource(R.string.commitments_cue_place, value)
        CueTypes.WIFI_CHARGING -> stringResource(R.string.commitments_cue_wifi_charging)
        CueTypes.CALENDAR -> stringResource(R.string.commitments_cue_calendar, value)
        CueTypes.TOPIC -> stringResource(R.string.commitments_cue_topic, value)
        else -> value
    }
}

@Composable
private fun cueStateLabel(state: String): String = stringResource(
    when (state) {
        CueStates.DRAFT -> R.string.commitments_cue_state_draft
        CueStates.ARMED -> R.string.commitments_cue_state_armed
        CueStates.FIRED -> R.string.commitments_cue_state_fired
        CueStates.DONE -> R.string.commitments_cue_state_done
        else -> R.string.commitments_cue_state_off
    },
)

@Composable
private fun cueTypeLabel(type: String): String = stringResource(
    when (type) {
        CueTypes.PERSON -> R.string.commitments_cue_type_person
        CueTypes.APP -> R.string.commitments_cue_type_app
        CueTypes.PLACE -> R.string.commitments_cue_type_place
        CueTypes.WIFI_CHARGING -> R.string.commitments_cue_type_wifi_charging
        CueTypes.CALENDAR -> R.string.commitments_cue_type_calendar
        else -> R.string.commitments_cue_type_topic
    },
)

/**
 * Memory plan 3.3 - the "When…" step: someone writes, an app opens, a place, Wi-Fi + charging,
 * before a calendar event, or a topic in chat. "Use this" stays off until the choice is complete.
 * Apps are listed with their real icons.
 */
@Composable
private fun CuePickerContent(
    apps: List<LaunchableApp>?,
    places: List<KnownPlaceEntity>,
    appIcons: Map<String, ImageBitmap>,
    onNeedIcons: (Collection<String>) -> Unit,
    onPick: (CueSpec) -> Unit,
    onBack: () -> Unit,
) {
    var type by rememberSaveable { mutableStateOf(CueTypes.PERSON) }
    var text by rememberSaveable { mutableStateOf("") }
    var app by remember { mutableStateOf<LaunchableApp?>(null) }
    var place by remember { mutableStateOf<KnownPlaceEntity?>(null) }
    var minutes by rememberSaveable { mutableIntStateOf(CommitmentsVM.CALENDAR_MINUTES[1]) }
    val spec = CommitmentsVM.pickedCue(type, text, app, place, minutes)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 16.dp)
            .navigationBarsPadding()
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(stringResource(R.string.commitments_cue_picker_title), style = MaterialTheme.typography.headlineSmall)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            CUE_PICKER_TYPES.forEach { option ->
                AppFilterChip(
                    selected = type == option,
                    onClick = {
                        type = option
                        text = ""
                    },
                    label = { Text(cueTypeLabel(option), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
        when (type) {
            CueTypes.PERSON -> CueTextField(text, { text = it }, R.string.commitments_cue_person_label)
            CueTypes.APP -> {
                CueTextField(text, { text = it }, R.string.commitments_cue_app_search)
                if (apps == null) {
                    SkeletonList(rows = 3)
                } else {
                    val query = foldForMatch(text.trim())
                    val shown = apps
                        .filter { query.isEmpty() || foldForMatch(it.label).contains(query) }
                        .take(APP_PICKER_LIMIT)
                    val shownPackages = shown.map { it.pkg }
                    LaunchedEffect(shownPackages) { onNeedIcons(shownPackages) }
                    if (shown.isEmpty()) CueHint(R.string.commitments_cue_apps_none)
                    shown.forEach { option ->
                        AppPickRow(
                            label = option.label,
                            icon = appIcons[option.pkg],
                            selected = app?.pkg == option.pkg,
                            onClick = { app = option },
                        )
                    }
                }
            }
            CueTypes.PLACE -> {
                if (places.isEmpty()) CueHint(R.string.commitments_cue_places_none)
                places.forEach { option ->
                    AppSheetItem(
                        text = PlaceVisits.labelOf(option),
                        icon = HugeIcons.MapPin,
                        onClick = { place = option },
                        selected = place?.placeKey == option.placeKey,
                    )
                }
            }
            CueTypes.WIFI_CHARGING -> CueHint(R.string.commitments_cue_wifi_charging_hint)
            CueTypes.CALENDAR -> {
                CueTextField(text, { text = it }, R.string.commitments_cue_calendar_label)
                Text(
                    text = stringResource(R.string.commitments_cue_calendar_minutes),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    CommitmentsVM.CALENDAR_MINUTES.forEach { option ->
                        AppFilterChip(
                            selected = minutes == option,
                            onClick = { minutes = option },
                            label = { Text(option.toString(), maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
            CueTypes.TOPIC -> CueTextField(text, { text = it }, R.string.commitments_cue_topic_label)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            AppQuietButton(onClick = onBack) {
                Text(stringResource(R.string.cancel))
            }
            AppPrimaryButton(onClick = { spec?.let(onPick) }, enabled = spec != null) {
                Text(stringResource(R.string.commitments_cue_use))
            }
        }
    }
}

/** One app in the picker: its real icon (the phone glyph until it loads), its name, a tick when chosen. */
@Composable
private fun AppPickRow(
    label: String,
    icon: ImageBitmap?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            if (icon != null) {
                Image(bitmap = icon, contentDescription = null, modifier = Modifier.size(28.dp))
            } else {
                Icon(HugeIcons.SmartPhone01, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(HugeIcons.Tick01, contentDescription = null, tint = colors.primary, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun CueTextField(
    value: String,
    onValueChange: (String) -> Unit,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
) {
    AppTextField(
        value = value,
        onValueChange = { onValueChange(it.take(CUE_VALUE_MAX_CHARS)) },
        labelText = stringResource(label),
        singleLine = true,
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun CueHint(@StringRes text: Int, modifier: Modifier = Modifier) {
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
