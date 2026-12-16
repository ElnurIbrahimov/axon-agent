package me.rerere.rikkahub.ui.components.room

import android.util.Log
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Crown
import me.rerere.hugeicons.stroke.UserGroup
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.components.subagent.LiveDot
import me.rerere.rikkahub.ui.components.subagent.SubAgentRosterOps
import me.rerere.rikkahub.ui.components.subagent.TeammateFace
import me.rerere.rikkahub.ui.components.subagent.rememberTeammateInks
import me.rerere.rikkahub.ui.components.subagent.teammateActivity
import me.rerere.rikkahub.ui.components.subagent.teammateRingPresence
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import me.rerere.rikkahub.ui.hooks.LocalMotionHeld
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import me.rerere.rikkahub.ui.theme.AppMotion
import me.rerere.rikkahub.ui.theme.Kiln
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/** Crew chats shown before "Show all crew chats". */
private const val ROOMS_FOLDED = 5

private const val TAG = "CreateRoomSheet"

/**
 * The drawer's Crew section (B7: the Team and Rooms sections in one). First the current
 * assistant's crew in his own order: each member's face in its colour, its name and the line the
 * lead routes on; while one works, in any chat, its ring orbits and a softly pulsing dot says what
 * it is doing ("Searching the web"); one he turned off reads "Off". Then the crew chats across
 * assistants, each with its members' faces, and "New crew chat". With no crew member and no crew
 * chat it is one quiet "Add a crew member" row. Switching assistants crossfades the crew.
 */
@Composable
fun DrawerCrewSection(
    ownerId: Uuid,
    seats: List<SubAgentProfile>,
    live: StateFlow<Map<String, MemberLive>>,
    rooms: List<Conversation>,
    currentId: Uuid,
    assistants: List<Assistant>,
    running: Collection<Uuid>,
    onOpenSeat: (SubAgentProfile) -> Unit,
    onAddSeat: () -> Unit,
    /** Opens a crew chat. */
    onOpen: (Conversation) -> Unit,
    onNewRoom: () -> Unit,
    modifier: Modifier = Modifier,
    /** The side panel is open: crew members at rest turn slowly. False holds them still (no frame loop). */
    visible: Boolean = false,
) {
    val members by live.collectAsStateWithLifecycle()
    val reduced = rememberReducedMotion()
    val working = remember(members, seats) { SubAgentRosterOps.workingIds(members, seats) }
    // The soft accent: primary at label size on the card was just under 4.5:1.
    val accent = MaterialTheme.appSurfaces.onAccentContainer
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 10.dp),
        ) {
            Text(
                text = stringResource(R.string.room_drawer_section),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() },
            )
            if (working.isNotEmpty()) {
                Text(
                    text = " · " + pluralStringResource(R.plurals.subagent_roster_working, working.size, working.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.weight(1f))
            val addLabel = stringResource(R.string.subagent_roster_add_label)
            Surface(
                onClick = onAddSeat,
                shape = CircleShape,
                color = Color.Transparent,
                modifier = Modifier.semantics { contentDescription = addLabel },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(14.dp), tint = accent)
                    Text(
                        text = stringResource(R.string.subagent_roster_add),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                    )
                }
            }
        }
        if (seats.isEmpty() && rooms.isEmpty()) {
            EmptyCrewRow(onAdd = onAddSeat)
            return@Column
        }
        AnimatedContent(
            targetState = CrewView(ownerId, seats),
            contentKey = { it.ownerId },
            transitionSpec = {
                if (reduced) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    fadeIn(tween(CREW_SWITCH_MS)) togetherWith fadeOut(tween(CREW_SWITCH_MS))
                }
            },
            label = "crewSwitch",
        ) { view ->
            // Closed, the panel stays composed: its rings, dots and sculptures hold still (no
            // frame loop) and show where each run stands the moment it opens.
            CompositionLocalProvider(LocalMotionHeld provides !visible) {
                CrewRows(view = view, members = members, working = working, onOpen = onOpenSeat, visible = visible)
            }
        }
        if (rooms.isNotEmpty()) CrewChatRows(rooms, currentId, assistants, running, onOpen, onNewRoom)
    }
}

/** One assistant's crew, the unit the section crossfades between. */
private data class CrewView(val ownerId: Uuid, val seats: List<SubAgentProfile>)

@Composable
private fun CrewRows(
    view: CrewView,
    members: Map<String, MemberLive>,
    working: Set<Uuid>,
    onOpen: (SubAgentProfile) -> Unit,
    visible: Boolean,
) {
    val seats = view.seats
    var expanded by rememberSaveable(view.ownerId) { mutableStateOf(false) }
    val inks = rememberTeammateInks(seats)
    if (seats.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth()) {
        SubAgentRosterOps.visibleRows(seats, expanded, working).forEach { seat ->
            CrewMemberRow(
                seat = seat,
                ink = inks.getValue(seat.id),
                runs = SubAgentRosterOps.liveRunsOf(members, seat.id),
                onClick = { onOpen(seat) },
                visible = visible,
            )
        }
        if (seats.size > SubAgentRosterOps.FOLDED_ROWS) {
            FoldToggle(
                text = if (expanded) {
                    stringResource(R.string.room_drawer_show_fewer)
                } else {
                    stringResource(R.string.subagent_roster_show_all, seats.size)
                },
                onClick = { expanded = !expanded },
            )
        }
    }
}

/** A crew member: face and ring, name in its colour, what it is good at; on the right what it is doing now, or "Off". */
@Composable
private fun CrewMemberRow(
    seat: SubAgentProfile,
    ink: AgentInk,
    runs: List<MemberLive>,
    onClick: () -> Unit,
    visible: Boolean,
) {
    val running = runs.firstOrNull()
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        ) {
            TeammateFace(
                name = seat.name,
                avatar = seat.avatar,
                ink = ink,
                presence = teammateRingPresence(running?.state),
                dimmed = !seat.enabled,
                look = seat.look,
                image = seat.image,
                visible = visible,
            )
            Spacer(Modifier.size(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = seat.name,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (seat.enabled) ink.ink else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    when {
                        running != null -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .widthIn(max = LIVE_LABEL_MAX),
                        ) {
                            LiveDot()
                            Spacer(Modifier.size(5.dp))
                            Text(
                                text = teammateActivity(running) + if (runs.size > 1) " ×${runs.size}" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        !seat.enabled -> Text(
                            text = stringResource(R.string.subagent_roster_off),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                if (seat.description.isNotBlank()) {
                    Text(
                        text = seat.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** No crew yet and no crew chat: one quiet row, a dashed empty face and what a crew member is for. */
@Composable
private fun EmptyCrewRow(onAdd: () -> Unit) {
    val outline = MaterialTheme.colorScheme.outline
    Surface(
        onClick = onAdd,
        color = Color.Transparent,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(CREW_FACE)) {
                Canvas(modifier = Modifier.size(CREW_FACE)) {
                    val stroke = 1.dp.toPx()
                    drawCircle(
                        color = outline,
                        radius = (size.minDimension - stroke) / 2f,
                        style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))),
                    )
                }
                Icon(
                    HugeIcons.Add01,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.size(10.dp))
            Text(
                text = stringResource(R.string.subagent_roster_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The crew chats across assistants, folded after [ROOMS_FOLDED], then "New crew chat". */
@Composable
private fun CrewChatRows(
    rooms: List<Conversation>,
    currentId: Uuid,
    assistants: List<Assistant>,
    running: Collection<Uuid>,
    onOpen: (Conversation) -> Unit,
    onNewRoom: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val dark = LocalDarkMode.current
    val accent = MaterialTheme.appSurfaces.onAccentContainer
    Column(modifier = Modifier.fillMaxWidth()) {
        val shown = if (expanded) rooms else rooms.take(ROOMS_FOLDED)
        shown.forEach { room ->
            RoomRow(
                room = room,
                selected = room.id == currentId,
                running = room.id in running,
                assistants = assistants,
                dark = dark,
                onClick = { onOpen(room) },
            )
        }
        if (rooms.size > ROOMS_FOLDED) {
            FoldToggle(
                text = if (expanded) {
                    stringResource(R.string.room_drawer_show_fewer)
                } else {
                    stringResource(R.string.room_drawer_show_all, rooms.size)
                },
                onClick = { expanded = !expanded },
            )
        }
        Surface(
            onClick = onNewRoom,
            color = Color.Transparent,
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.padding(horizontal = 4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(14.dp), tint = accent)
                Text(
                    text = stringResource(R.string.room_drawer_new),
                    style = MaterialTheme.typography.labelMedium,
                    color = accent,
                )
            }
        }
    }
}

/** "Show all (n)" / "Show fewer" under a folded list. */
@Composable
private fun FoldToggle(text: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        color = Color.Transparent,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
        )
    }
}

private val CREW_FACE = 30.dp
private val LIVE_LABEL_MAX = 132.dp
private const val CREW_SWITCH_MS = 200

@Composable
private fun RoomRow(
    room: Conversation,
    selected: Boolean,
    running: Boolean,
    assistants: List<Assistant>,
    dark: Boolean,
    onClick: () -> Unit,
) {
    val host = room.roomHostId ?: room.assistantId
    val defaultName = stringResource(R.string.assistant_page_default_assistant)
    val roster = remember(room.participants, host, assistants, dark, defaultName) {
        RoomRoster.of(host, RoomScheduler.members(host, room.participants), assistants, dark, defaultName)
    }
    val highlight by animateColorAsState(
        if (selected) MaterialTheme.appSurfaces.raised else MaterialTheme.appSurfaces.raised.copy(alpha = 0f),
        AppMotion.current.effects(),
        label = "roomRowHighlight",
    )
    Surface(
        onClick = onClick,
        color = highlight,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .semantics { this.selected = selected },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        ) {
            FaceStack(roster)
            Spacer(Modifier.size(10.dp))
            Text(
                // The same name the room's top bar shows: its title, else what it is for, else who.
                text = roomTitle(room.title, room.roomConfig.purpose, roster.members.map { it.name }, ", "),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (running || room.unread) {
                Box(
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
    }
}

/** Up to three members' faces, overlapping, each in its colour. */
@Composable
private fun FaceStack(roster: RoomRoster) {
    val faces = roster.members.take(3)
    Box(modifier = Modifier.width((22 + (faces.size - 1).coerceAtLeast(0) * 12).dp)) {
        faces.forEachIndexed { index, peer ->
            AgentFace(peer = peer, size = 22.dp, modifier = Modifier.padding(start = (index * 12).dp))
        }
    }
}

/**
 * Start a room. One tap on a template (board of advisors, sparring pair, research crew) adds its
 * new agents, each with a role, a voice card, a colour and, where he has several providers, a
 * different model family, and opens the room; his own agents are never changed. Or pick 2 to 6
 * agents (the first pick hosts; long-press another to make it host), see each one's role and
 * voice, make a new one in place, and say what the room is for. Two picked agents with the same
 * name get a warning: @mentions could reach the wrong one.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun CreateRoomSheet(
    assistants: List<Assistant>,
    onDismiss: () -> Unit,
    /** [kind]: chat or work as the sheet shows it (a chat room unless he picked work). */
    onCreate: (members: List<Uuid>, purpose: String, kind: me.rerere.rikkahub.room.RoomKind?) -> Unit,
) {
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val picked = remember { mutableStateListOf<Uuid>() }
    var purpose by remember { mutableStateOf("") }
    // Chat or work: a chat room until he taps one.
    var pickedKind by remember { mutableStateOf<me.rerere.rikkahub.room.RoomKind?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var newAgentOpen by remember { mutableStateOf(false) }
    val haptics = rememberAppHaptics()
    val dark = LocalDarkMode.current
    val byId = remember(assistants) { assistants.associateBy { it.id } }
    val kilns = remember(picked.toList(), assistants) {
        AgentColors.assign(picked.map { it to byId[it]?.accent })
    }
    val mixOptions = remember(settings.providers) { RoomModelMix.options(settings.providers) }
    val duplicates = remember(picked.toList(), assistants) { duplicateAgentNames(picked.mapNotNull { byId[it]?.name }) }
    // New agents are named apart from the assistants he sees: a hidden crew member's name (it is
    // only ever reached through its lead) never turns "Scout" into "Scout 2".
    val visibleNames = remember(assistants) { visibleAgentNames(assistants) }

    // The one write: his agents plus the new ones (an id already there is never replaced).
    suspend fun addAgents(agents: List<Assistant>): Boolean = try {
        settingsStore.update { stored ->
            val known = stored.assistants.map { it.id }.toSet()
            stored.copy(assistants = stored.assistants + agents.filter { it.id !in known })
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "could not save the new agents", error)
        false
    }

    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // The house title: the serif, as on the New teammate page.
            Text(
                text = stringResource(R.string.room_drawer_new),
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.room_templates),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() },
            )
            RoomTemplate.entries.forEach { template ->
                val title = stringResource(templateTitle(template))
                TemplateRow(
                    template = template,
                    title = title,
                    description = stringResource(templateDescription(template)),
                    enabled = !busy,
                    dark = dark,
                    onClick = {
                        busy = true
                        failed = false
                        scope.launch {
                            val agents = RoomTemplates.build(
                                template = template,
                                existingNames = visibleNames,
                                options = mixOptions,
                                defaultModel = settings.chatModelId,
                            )
                            if (addAgents(agents)) {
                                haptics.confirm()
                                // A template is a team for work.
                                onCreate(agents.map { it.id }, title, me.rerere.rikkahub.room.RoomKind.WORK)
                            } else {
                                haptics.reject()
                                failed = true
                            }
                            busy = false
                        }
                    },
                )
            }
            if (failed) {
                Text(
                    text = stringResource(R.string.room_create_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                text = stringResource(R.string.room_pick_agents),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .semantics { heading() },
            )
            Text(
                text = stringResource(R.string.room_create_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Crew members are not picked by hand: they work for their lead (and the first pick leads).
                assistants.filterNot { it.isCrewMember() }.forEach { assistant ->
                    val order = picked.indexOf(assistant.id)
                    val ink = kilns[assistant.id]?.let { AgentColors.ink(it, dark) }
                    AgentTile(
                        assistant = assistant,
                        ink = ink,
                        order = order,
                        onClick = {
                            when {
                                order >= 0 -> {
                                    picked.remove(assistant.id)
                                    haptics.tick()
                                }

                                picked.size >= RoomScheduler.MAX_MEMBERS -> haptics.reject()
                                else -> {
                                    picked.add(assistant.id)
                                    haptics.tick()
                                }
                            }
                        },
                        onLongClick = {
                            // Long-press makes this agent the host (picking it if needed).
                            if (order != 0 && (order >= 0 || picked.size < RoomScheduler.MAX_MEMBERS)) {
                                picked.remove(assistant.id)
                                picked.add(0, assistant.id)
                                haptics.confirm()
                            }
                        },
                    )
                }
                NewAgentTile(open = newAgentOpen, onClick = { newAgentOpen = !newAgentOpen })
            }
            if (newAgentOpen) {
                NewAgentForm(
                    existingNames = visibleNames,
                    enabled = !busy,
                    onAdd = { agent ->
                        busy = true
                        failed = false
                        scope.launch {
                            if (addAgents(listOf(agent))) {
                                if (picked.size < RoomScheduler.MAX_MEMBERS) picked.add(agent.id)
                                haptics.confirm()
                                newAgentOpen = false
                            } else {
                                haptics.reject()
                                failed = true
                            }
                            busy = false
                        }
                    },
                )
            }
            if (duplicates.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(HugeIcons.Alert02, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.appSurfaces.warning)
                    Text(
                        text = stringResource(R.string.room_duplicate_names, duplicates.joinToString(", ")),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.appSurfaces.warning,
                    )
                }
            }
            // Who is in: each picked agent's role and voice, so a room of look-alikes shows itself.
            picked.toList().forEachIndexed { index, id ->
                val assistant = byId[id] ?: return@forEachIndexed
                PickedAgentRow(
                    assistant = assistant,
                    ink = kilns[id]?.let { AgentColors.ink(it, dark) },
                    host = index == 0,
                )
            }
            AppTextField(
                value = purpose,
                onValueChange = { purpose = it.take(120) },
                placeholder = { Text(stringResource(R.string.room_create_purpose)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            RoomKindChoice(
                kind = pickedKind ?: me.rerere.rikkahub.room.RoomKind.SOCIAL,
                onPick = { kind ->
                    pickedKind = kind
                    haptics.tick()
                },
            )
            if (picked.size >= RoomScheduler.MIN_MEMBERS) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(HugeIcons.UserGroup, contentDescription = null, modifier = Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = pluralStringResource(R.plurals.room_create_cost, picked.size, picked.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            AppPrimaryButton(
                onClick = {
                    haptics.confirm()
                    onCreate(picked.toList(), purpose, pickedKind ?: me.rerere.rikkahub.room.RoomKind.SOCIAL)
                },
                enabled = picked.size >= RoomScheduler.MIN_MEMBERS && !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.room_create_action))
            }
        }
    }
}

/** Chat or work, two options; the hint under them says what the picked one means. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoomKindChoice(kind: me.rerere.rikkahub.room.RoomKind, onPick: (me.rerere.rikkahub.room.RoomKind) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            me.rerere.rikkahub.room.RoomKind.entries.forEach { option ->
                me.rerere.rikkahub.ui.components.ui.AppFilterChip(
                    selected = option == kind,
                    onClick = { onPick(option) },
                    label = {
                        Text(
                            stringResource(
                                if (option == me.rerere.rikkahub.room.RoomKind.SOCIAL) R.string.room_kind_chat else R.string.room_kind_work,
                            ),
                        )
                    },
                )
            }
        }
        Text(
            text = stringResource(
                if (kind == me.rerere.rikkahub.room.RoomKind.SOCIAL) R.string.room_kind_chat_desc else R.string.room_kind_work_desc,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun templateTitle(template: RoomTemplate): Int = when (template) {
    RoomTemplate.BOARD -> R.string.room_template_board
    RoomTemplate.SPARRING -> R.string.room_template_sparring
    RoomTemplate.RESEARCH -> R.string.room_template_research
}

private fun templateDescription(template: RoomTemplate): Int = when (template) {
    RoomTemplate.BOARD -> R.string.room_template_board_desc
    RoomTemplate.SPARRING -> R.string.room_template_sparring_desc
    RoomTemplate.RESEARCH -> R.string.room_template_research_desc
}

/**
 * A template: the faces it brings (sculptures in their colours, two by two, none covering another),
 * what it is, and how many agents it adds.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateRow(
    template: RoomTemplate,
    title: String,
    description: String,
    enabled: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
) {
    val agents = remember(template) { RoomTemplates.agents(template) }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.appSurfaces.raised,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            // One width for every template, so the titles line up card to card.
            FlowRow(
                maxItemsInEachRow = 2,
                horizontalArrangement = Arrangement.spacedBy(TEMPLATE_FACE_GAP),
                verticalArrangement = Arrangement.spacedBy(TEMPLATE_FACE_GAP),
                modifier = Modifier.width(TEMPLATE_FACE * 2 + TEMPLATE_FACE_GAP),
            ) {
                agents.forEach { agent ->
                    AgentFace(
                        name = agent.name,
                        source = assistantFaceSource(agent.name, Avatar.Dummy, look = agent.look),
                        ink = AgentColors.ink(Kiln.fromWire(agent.accent) ?: Kiln.SLATE, dark),
                        size = TEMPLATE_FACE,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = pluralStringResource(R.plurals.room_template_adds, agents.size, agents.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                )
            }
        }
    }
}

/**
 * One of his agents to pick: face (its sculpture in its own colour; ringed in its room colour once
 * picked), name (in that colour), its room role, the host's crown.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AgentTile(
    assistant: Assistant,
    ink: AgentInk?,
    order: Int,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(72.dp)
            .clip(MaterialTheme.shapes.small)
            .semantics { selected = order >= 0 }
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 6.dp),
    ) {
        AssistantFace(assistant = assistant, ink = ink, size = 56.dp)
        Spacer(Modifier.size(4.dp))
        Text(
            text = RoomText.memberName(assistant.name, stringResource(R.string.assistant_page_default_assistant)),
            style = MaterialTheme.typography.labelMedium,
            color = ink?.ink ?: MaterialTheme.colorScheme.onSurface,
            fontWeight = if (order >= 0) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        if (assistant.roomRole.isNotBlank()) {
            Text(
                text = assistant.roomRole,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        if (order == 0) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Icon(HugeIcons.Crown, contentDescription = null, modifier = Modifier.size(11.dp), tint = ink?.ink ?: MaterialTheme.colorScheme.primary)
                Text(
                    text = stringResource(R.string.room_create_host),
                    style = MaterialTheme.typography.labelSmall,
                    color = ink?.ink ?: MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** The last tile: make a new agent here. */
@Composable
private fun NewAgentTile(open: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(72.dp)
            .clip(MaterialTheme.shapes.small)
            .semantics { selected = open }
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(MaterialTheme.appSurfaces.raised),
        ) {
            Icon(HugeIcons.Add01, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.size(4.dp))
        Text(
            text = stringResource(R.string.room_new_agent),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** A new agent in three fields: its name, its role in rooms, its voice card. */
@Composable
private fun NewAgentForm(existingNames: List<String>, enabled: Boolean, onAdd: (Assistant) -> Unit) {
    var name by remember { mutableStateOf("") }
    var role by remember { mutableStateOf("") }
    var voice by remember { mutableStateOf("") }
    val finalName = remember(name, existingNames) { uniqueAgentName(name, existingNames) }
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.appSurfaces.raised, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppTextField(
                value = name,
                onValueChange = { name = it.take(NAME_MAX) },
                labelText = stringResource(R.string.room_new_agent_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (name.isNotBlank() && finalName != name.trim()) {
                Text(
                    text = stringResource(R.string.room_new_agent_renamed, name.trim(), finalName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.appSurfaces.warning,
                )
            }
            AppTextField(
                value = role,
                onValueChange = { role = it.take(ROLE_MAX) },
                labelText = stringResource(R.string.room_new_agent_role),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            AppTextField(
                value = voice,
                onValueChange = { voice = it.take(VOICE_CARD_MAX) },
                labelText = stringResource(R.string.room_voice_card),
                placeholder = { Text(stringResource(R.string.room_voice_card_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            AppQuietButton(
                onClick = { onAdd(RoomTemplates.newAgent(name, role, voice, existingNames)) },
                enabled = enabled && name.isNotBlank(),
                accent = true,
            ) {
                Text(stringResource(R.string.room_new_agent_add))
            }
        }
    }
}

/** A picked agent: face, name, host crown, and its role and voice card (or that it has neither). */
@Composable
private fun PickedAgentRow(assistant: Assistant, ink: AgentInk?, host: Boolean) {
    val details = listOf(assistant.roomRole, assistant.voiceCard).map { it.trim() }.filter { it.isNotEmpty() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AssistantFace(assistant = assistant, ink = ink, size = 30.dp)
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = RoomText.memberName(assistant.name, stringResource(R.string.assistant_page_default_assistant)),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = ink?.ink ?: MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (host) Icon(HugeIcons.Crown, contentDescription = stringResource(R.string.room_host_badge), modifier = Modifier.size(12.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                text = details.joinToString(" · ").ifEmpty { stringResource(R.string.room_agent_no_voice) },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The names a new agent is kept apart from: every assistant he can pick, never a hidden crew member. */
internal fun visibleAgentNames(assistants: List<Assistant>): List<String> =
    assistants.filterNot { it.isCrewMember() }.map { it.name }

private val TEMPLATE_FACE = 24.dp
private val TEMPLATE_FACE_GAP = 4.dp

private const val NAME_MAX = 40
private const val ROLE_MAX = 120
