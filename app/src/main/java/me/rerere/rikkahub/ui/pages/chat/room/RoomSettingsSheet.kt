package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Crown
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomAnswers
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.room.RoomVoice
import me.rerere.rikkahub.ui.components.room.AssistantFace
import me.rerere.rikkahub.ui.components.room.ModelFamily
import me.rerere.rikkahub.ui.components.room.RoomModelMix
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.components.room.VOICE_CARD_MAX
import me.rerere.rikkahub.ui.components.room.draftVoiceCard
import me.rerere.rikkahub.ui.components.room.voiceCard
import me.rerere.rikkahub.ui.components.room.withVoiceCard
import org.koin.compose.koinInject
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCardGroup
import me.rerere.rikkahub.ui.components.ui.AppCardRow
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTabs
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import kotlin.uuid.Uuid

/**
 * The one place a room's shape is edited, in three tabs.
 *
 *  - **Members**: each agent with its colour, its model here and how readily it speaks; tap one
 *    for its voice, its model in this room only, its colour, host and remove. Then who may talk to
 *    whom, everyone-at-once, the room's purpose, and ending the room.
 *  - **Board**: the room's shared work.
 *  - **Budget**: today's spend against the room's daily limit.
 *
 * "End room" turns the room back into a chat: the transcript and who-said-what stay.
 */
@Composable
fun RoomSettingsSheet(
    mode: RoomMode,
    members: List<Assistant>,
    hostId: Uuid?,
    available: List<Assistant>,
    onModeChange: (RoomMode) -> Unit,
    onAdd: (Uuid) -> Unit,
    onRemove: (Uuid) -> Unit,
    onHostChange: (Uuid) -> Unit,
    /** The board, and the one action a user owns on it. */
    boardTasks: List<me.rerere.rikkahub.data.db.entity.RoomTaskEntity> = emptyList(),
    boardMemberNames: Map<String, String> = emptyMap(),
    onDropTask: (String) -> Unit = {},
    /** C3 - the claims list; the owner may take a row off it. */
    boardClaims: List<me.rerere.rikkahub.data.db.entity.RoomClaimEntity> = emptyList(),
    onWithdrawClaim: (String) -> Unit = {},
    onEndRoom: () -> Unit,
    onDismiss: () -> Unit,
    config: RoomConfig = RoomConfig(),
    onConfigChange: ((RoomConfig) -> RoomConfig) -> Unit = {},
    roster: RoomRoster? = null,
    /** Model id -> model, for names and the per-room model picker. */
    modelNameOf: (Uuid?) -> String? = { null },
    onPickModel: (member: Uuid) -> Unit = {},
    onColour: (member: Uuid, kiln: Kiln?) -> Unit = { _, _ -> },
    /** Today's spend, formatted ("$0.12"). */
    spentToday: String = "",
) {
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = config.purpose.ifBlank { stringResource(R.string.room_settings_title) },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (mode == RoomMode.NONE) {
                // A chat becomes a room by adding a second agent.
                Text(
                    text = stringResource(R.string.room_drawer_off),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (members.size >= me.rerere.rikkahub.room.RoomScheduler.MIN_MEMBERS) {
                    AppQuietButton(onClick = { onModeChange(RoomMode.MENTION) }) {
                        Text(stringResource(R.string.room_resume))
                    }
                }
                CandidateList(members, available, onAdd)
                return@Column
            }
            var tab by rememberSaveable { mutableIntStateOf(0) }
            AppTabs(
                tabs = listOf(
                    stringResource(R.string.room_tab_members),
                    stringResource(R.string.room_tab_board),
                    stringResource(R.string.room_tab_budget),
                ),
                selectedIndex = tab,
                onSelect = { tab = it },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize()
                    .verticalScroll(rememberScrollState())
                    .weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (tab) {
                    0 -> MembersTab(
                        members = members,
                        hostId = hostId,
                        available = available,
                        config = config,
                        onConfigChange = onConfigChange,
                        roster = roster,
                        modelNameOf = modelNameOf,
                        onPickModel = onPickModel,
                        onColour = onColour,
                        onAdd = onAdd,
                        onRemove = onRemove,
                        onHostChange = onHostChange,
                        onEndRoom = onEndRoom,
                    )
                    1 -> RoomBoardSection(
                        tasks = boardTasks,
                        memberNames = boardMemberNames,
                        onDrop = onDropTask,
                        claims = boardClaims,
                        onWithdrawClaim = onWithdrawClaim,
                    )
                    else -> BudgetTab(config = config, spentToday = spentToday, onConfigChange = onConfigChange)
                }
            }
        }
    }
}

@Composable
private fun MembersTab(
    members: List<Assistant>,
    hostId: Uuid?,
    available: List<Assistant>,
    config: RoomConfig,
    onConfigChange: ((RoomConfig) -> RoomConfig) -> Unit,
    roster: RoomRoster?,
    modelNameOf: (Uuid?) -> String?,
    onPickModel: (Uuid) -> Unit,
    onColour: (Uuid, Kiln?) -> Unit,
    onAdd: (Uuid) -> Unit,
    onRemove: (Uuid) -> Unit,
    onHostChange: (Uuid) -> Unit,
    onEndRoom: () -> Unit,
) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val settingsStore = koinInject<SettingsStore>()
    // Voice cards are saved as a detail closes, which can be the sheet closing: the app's scope
    // outlives it (its handler logs a failed write).
    val appScope = koinInject<AppScope>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val saveVoiceCard: (Uuid, String) -> Unit = { id, card ->
        appScope.launch {
            settingsStore.update { stored ->
                stored.copy(assistants = stored.assistants.map { if (it.id == id) it.withVoiceCard(card) else it })
            }
        }
    }
    // Mix models: members on different model families, in this room only.
    val mixOptions = remember(settings.providers) { RoomModelMix.options(settings.providers) }
    val canMix = RoomModelMix.canMix(mixOptions)
    var mixed by rememberSaveable { mutableStateOf(false) }
    AppCardGroup {
        item {
            AppCardRow(
                title = stringResource(R.string.room_mix_models),
                subtitle = stringResource(
                    when {
                        !canMix -> R.string.room_mix_models_none
                        mixed -> R.string.room_mix_models_done
                        else -> R.string.room_mix_models_desc
                    }
                ),
                enabled = canMix,
                onClick = if (canMix) {
                    {
                        val changes = RoomModelMix.mix(
                            members = members.map { it.id },
                            current = { id -> config.modelOf(id) ?: members.firstOrNull { it.id == id }?.chatModelId ?: settings.chatModelId },
                            options = mixOptions,
                        )
                        if (changes.isNotEmpty()) {
                            onConfigChange { stored ->
                                stored.copy(models = stored.models + changes.map { (member, model) -> member.toString() to model.toString() })
                            }
                        }
                        mixed = true
                    }
                } else {
                    null
                },
            )
        }
    }
    members.forEach { member ->
        val ink = roster?.peer(member.id)?.ink
        val roomModel = config.modelOf(member.id)
        val modelName = modelNameOf(roomModel ?: member.chatModelId)?.let { ModelFamily.headerLine(it) }
        val voice = config.voiceOf(member.id)
        val expanded = open == member.id.toString()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.appSurfaces.raised)
                .animateContentSize(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { open = if (expanded) null else member.id.toString() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AssistantFace(assistant = member, ink = ink, size = 36.dp)
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = RoomText.memberName(member.name, stringResource(R.string.assistant_page_default_assistant)),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = ink?.ink ?: MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (member.id == hostId) {
                            Icon(
                                imageVector = HugeIcons.Crown,
                                contentDescription = stringResource(R.string.room_host_badge),
                                modifier = Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // Its role, under its name; nothing when it has none.
                    val role = member.roomRole.trim()
                    if (role.isNotEmpty()) {
                        Text(
                            text = role,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = listOfNotNull(
                            modelName?.let { if (roomModel != null) stringResource(R.string.room_model_here, it) else it },
                            voiceLabel(voice),
                        ).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // Its voice card: what makes it sound like itself in the room.
                    Text(
                        text = member.voiceCard.ifBlank { stringResource(R.string.room_voice_card_missing) },
                        style = MaterialTheme.typography.bodySmall,
                        fontStyle = if (member.voiceCard.isBlank()) FontStyle.Normal else FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (member.voiceCard.isBlank()) 0.6f else 1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AnimatedVisibility(visible = expanded) {
                MemberDetail(
                    member = member,
                    onVoiceCard = { card -> saveVoiceCard(member.id, card) },
                    isHost = member.id == hostId,
                    canRemove = members.size > RoomScheduler.MIN_MEMBERS,
                    voice = voice,
                    current = ink?.kiln,
                    roomModelSet = roomModel != null,
                    onVoice = { chosen ->
                        onConfigChange { it.copy(voices = it.voices + (member.id.toString() to chosen)) }
                    },
                    onPickModel = { onPickModel(member.id) },
                    onSameModel = { onConfigChange { it.copy(models = it.models - member.id.toString()) } },
                    onColour = { kiln -> onColour(member.id, kiln) },
                    onMakeHost = { onHostChange(member.id) },
                    onRemove = {
                        open = null
                        onRemove(member.id)
                    },
                )
            }
        }
    }
    CandidateList(members, available, onAdd)
    AnswersChoice(current = config.answers, onChoose = { choice -> onConfigChange { it.withAnswers(choice) } })
    AppCardGroup {
        // N3 - chat or work: his pick is stored and wins over what the room reads like.
        item {
            AppCardRow(
                title = stringResource(R.string.room_kind_work_room),
                subtitle = stringResource(R.string.room_kind_work_room_desc),
                checked = config.kindOf() == me.rerere.rikkahub.room.RoomKind.WORK,
                onCheckedChange = { on ->
                    onConfigChange { it.copy(kind = if (on) me.rerere.rikkahub.room.RoomKind.WORK else me.rerere.rikkahub.room.RoomKind.SOCIAL) }
                },
            )
        }
        item {
            AppCardRow(
                title = stringResource(R.string.room_agent_talk),
                subtitle = stringResource(R.string.room_agent_talk_desc),
                checked = config.agentTalk,
                onCheckedChange = { on -> onConfigChange { it.copy(agentTalk = on) } },
            )
        }
        item {
            AppCardRow(
                title = stringResource(R.string.room_standup),
                subtitle = stringResource(R.string.room_standup_desc, config.standupHour ?: STANDUP_HOUR),
                checked = config.standupHour != null,
                onCheckedChange = { on -> onConfigChange { it.copy(standupHour = if (on) STANDUP_HOUR else null) } },
            )
        }
        // A chat room of up to five has no quick pick (each member takes its own turn) and never
        // runs a react round: those switches would do nothing there.
        val work = config.kindOf() == me.rerere.rikkahub.room.RoomKind.WORK
        if (work || members.size > RoomConfig.SOCIAL_OPEN_MAX) {
            item {
                AppCardRow(
                    title = stringResource(R.string.room_smart_pick),
                    subtitle = stringResource(R.string.room_smart_pick_desc),
                    checked = config.smartPick,
                    onCheckedChange = { on -> onConfigChange { it.copy(smartPick = on) } },
                )
            }
        }
        if (work) {
            item {
                AppCardRow(
                    title = stringResource(R.string.room_react_round),
                    subtitle = stringResource(R.string.room_react_round_desc),
                    checked = config.reactRound,
                    onCheckedChange = { on -> onConfigChange { it.copy(reactRound = on) } },
                )
            }
        }
    }
    // Seeded once and saved when the tab or sheet closes (saving per keystroke trimmed the
    // space being typed and rewrote the room each time).
    var purpose by rememberSaveable { mutableStateOf(config.purpose) }
    val purposeNow by androidx.compose.runtime.rememberUpdatedState(purpose)
    val storedPurpose by androidx.compose.runtime.rememberUpdatedState(config.purpose)
    val savePurpose by androidx.compose.runtime.rememberUpdatedState(onConfigChange)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            val next = purposeNow.trim()
            if (next != storedPurpose) savePurpose { it.copy(purpose = next) }
        }
    }
    AppTextField(
        value = purpose,
        onValueChange = { text -> purpose = text.take(PURPOSE_MAX) },
        labelText = stringResource(R.string.room_purpose),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    AppQuietButton(onClick = onEndRoom) {
        Text(stringResource(R.string.room_end_room))
    }
    Text(
        text = stringResource(R.string.room_end_room_desc),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 12.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemberDetail(
    member: Assistant,
    onVoiceCard: (String) -> Unit,
    isHost: Boolean,
    canRemove: Boolean,
    voice: RoomVoice,
    current: Kiln?,
    roomModelSet: Boolean,
    onVoice: (RoomVoice) -> Unit,
    onPickModel: () -> Unit,
    onSameModel: () -> Unit,
    onColour: (Kiln?) -> Unit,
    onMakeHost: () -> Unit,
    onRemove: () -> Unit,
) {
    Column(
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        VoiceCardEditor(member = member, onSave = onVoiceCard)
        Text(stringResource(R.string.room_voice), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RoomVoice.entries.forEach { option ->
                AppFilterChip(selected = option == voice, onClick = { onVoice(option) }, label = { Text(voiceLabel(option)) })
            }
        }
        Text(
            text = voiceHint(voice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(stringResource(R.string.room_model_in_room), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AppQuietButton(onClick = onPickModel, accent = true) { Text(stringResource(R.string.room_model_pick)) }
            if (roomModelSet) AppQuietButton(onClick = onSameModel) { Text(stringResource(R.string.room_model_same)) }
        }
        Text(stringResource(R.string.room_colour), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ColourSwatches(current = current, explicit = member.accent != null, onColour = onColour)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!isHost) AppQuietButton(onClick = onMakeHost) { Text(stringResource(R.string.room_make_host)) }
            if (canRemove) {
                AppQuietButton(onClick = onRemove, contentColor = MaterialTheme.colorScheme.error) {
                    Text(stringResource(R.string.room_remove_member))
                }
            }
        }
    }
}

/**
 * The member's voice card: one line on how it talks here. "Draft" writes one from its own
 * instructions (one quick call: the fast model, else its own); either way it is saved when the
 * detail closes, or at once after a draft.
 */
@Composable
private fun VoiceCardEditor(member: Assistant, onSave: (String) -> Unit) {
    var card by rememberSaveable(member.id.toString()) { mutableStateOf(member.voiceCard) }
    // A card drafted in the background while this is open shows here, unless he already typed;
    // otherwise closing would save the blank it opened with over the draft.
    var seen by rememberSaveable(member.id.toString()) { mutableStateOf(member.voiceCard) }
    androidx.compose.runtime.LaunchedEffect(member.voiceCard) {
        if (card == seen) card = member.voiceCard
        seen = member.voiceCard
    }
    var drafting by remember { mutableStateOf(false) }
    var draftFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val cardNow by androidx.compose.runtime.rememberUpdatedState(card)
    val stored by androidx.compose.runtime.rememberUpdatedState(member.voiceCard)
    val save by androidx.compose.runtime.rememberUpdatedState(onSave)
    androidx.compose.runtime.DisposableEffect(Unit) {
        onDispose {
            val next = cardNow.trim()
            if (next != stored) save(next)
        }
    }
    Text(stringResource(R.string.room_voice_card), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    AppTextField(
        value = card,
        onValueChange = { text ->
            card = text.take(VOICE_CARD_MAX)
            draftFailed = false
        },
        placeholder = { Text(stringResource(R.string.room_voice_card_hint)) },
        singleLine = true,
        enabled = !drafting,
        modifier = Modifier.fillMaxWidth(),
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        AppQuietButton(
            onClick = {
                drafting = true
                draftFailed = false
                scope.launch {
                    val drafted = draftVoiceCard(member)
                    drafting = false
                    if (drafted.isNullOrBlank()) {
                        draftFailed = true
                    } else {
                        card = drafted
                        onSave(drafted)
                    }
                }
            },
            enabled = !drafting,
            accent = true,
        ) {
            Text(stringResource(if (drafting) R.string.room_voice_card_drafting else R.string.room_voice_card_draft))
        }
        if (draftFailed) {
            Text(
                text = stringResource(R.string.room_voice_card_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColourSwatches(current: Kiln?, explicit: Boolean, onColour: (Kiln?) -> Unit) {
    val dark = LocalDarkMode.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Kiln.entries.forEach { kiln ->
            val ink = AgentColors.ink(kiln, dark).ink
            val selected = explicit && kiln == current
            val label = kiln.wire
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(ink)
                    .then(
                        if (selected) Modifier.border(BorderStroke(3.dp, MaterialTheme.colorScheme.surface), CircleShape) else Modifier
                    )
                    .clickable { onColour(kiln) }
                    .semantics { contentDescription = label },
            )
        }
        AppFilterChip(
            selected = !explicit,
            onClick = { onColour(null) },
            label = { Text(stringResource(R.string.room_colour_auto)) },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BudgetTab(config: RoomConfig, spentToday: String, onConfigChange: ((RoomConfig) -> RoomConfig) -> Unit) {
    Text(stringResource(R.string.room_budget_today), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(
        text = config.capUsd?.let { cap ->
            stringResource(R.string.room_budget_of, spentToday, me.rerere.rikkahub.ui.components.message.formatCost(cap))
        } ?: spentToday,
        style = MaterialTheme.typography.headlineSmall,
    )
    Spacer(Modifier.height(4.dp))
    Text(stringResource(R.string.room_budget_daily), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BUDGETS.forEach { cap ->
            AppFilterChip(
                selected = config.capUsd == cap,
                onClick = { onConfigChange { it.withCap(cap) } },
                label = { Text(me.rerere.rikkahub.ui.components.message.formatCost(cap)) },
            )
        }
        AppFilterChip(
            selected = config.capUsd == null,
            onClick = { onConfigChange { it.withCap(0.0) } },
            label = { Text(stringResource(R.string.room_budget_none)) },
        )
    }
    Text(
        text = stringResource(R.string.room_budget_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun CandidateList(members: List<Assistant>, available: List<Assistant>, onAdd: (Uuid) -> Unit) {
    if (members.size >= RoomScheduler.MAX_MEMBERS || available.isEmpty()) return
    Text(
        text = stringResource(R.string.room_add_member),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = pluralStringResource(R.plurals.room_member_cap, RoomScheduler.MAX_MEMBERS, RoomScheduler.MAX_MEMBERS),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
    )
    available.take(RoomScheduler.MAX_MEMBERS - members.size).forEach { candidate ->
        Surface(
            onClick = { onAdd(candidate.id) },
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AssistantFace(assistant = candidate, ink = null, size = 26.dp)
                Text(
                    text = RoomText.memberName(candidate.name, stringResource(R.string.assistant_page_default_assistant)),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.room_add_member),
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * "How the room answers": one choice in place of the two switches that contradicted each other
 * ("everyone at once" and "lead first"), with what it means under it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnswersChoice(current: RoomAnswers, onChoose: (RoomAnswers) -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.room_answers),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RoomAnswers.entries.forEach { option ->
                AppFilterChip(selected = option == current, onClick = { onChoose(option) }, label = { Text(answersLabel(option)) })
            }
        }
        Text(
            text = stringResource(
                when (current) {
                    RoomAnswers.LEAD_FIRST -> R.string.room_answers_lead_desc
                    RoomAnswers.ALL_AT_ONCE -> R.string.room_answers_together_desc
                    RoomAnswers.TAKE_TURNS -> R.string.room_answers_turns_desc
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun answersLabel(answers: RoomAnswers): String = when (answers) {
    RoomAnswers.LEAD_FIRST -> stringResource(R.string.room_answers_lead)
    RoomAnswers.ALL_AT_ONCE -> stringResource(R.string.room_answers_together)
    RoomAnswers.TAKE_TURNS -> stringResource(R.string.room_answers_turns)
}

@Composable
fun voiceLabel(voice: RoomVoice): String = when (voice) {
    RoomVoice.NAMED_ONLY -> stringResource(R.string.room_voice_named)
    RoomVoice.QUIET -> stringResource(R.string.room_voice_quiet)
    RoomVoice.NORMAL -> stringResource(R.string.room_voice_normal)
    RoomVoice.CHATTY -> stringResource(R.string.room_voice_chatty)
}

@Composable
private fun voiceHint(voice: RoomVoice): String = when (voice) {
    RoomVoice.NAMED_ONLY -> stringResource(R.string.room_voice_named_desc)
    RoomVoice.QUIET -> stringResource(R.string.room_voice_quiet_desc)
    RoomVoice.NORMAL -> stringResource(R.string.room_voice_normal_desc)
    RoomVoice.CHATTY -> stringResource(R.string.room_voice_chatty_desc)
}

private val BUDGETS = listOf(0.50, 1.0, 2.0, 5.0)
private const val PURPOSE_MAX = 120

/** The morning standup's hour when switched on. */
private const val STANDUP_HOUR = 8
