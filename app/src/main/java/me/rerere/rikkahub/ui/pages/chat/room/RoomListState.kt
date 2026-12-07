package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomAgreement
import me.rerere.rikkahub.room.RoomCatchUpCard
import me.rerere.rikkahub.room.RoomCatchUpVisit
import me.rerere.rikkahub.room.RoomDecide
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomRoundLine
import me.rerere.rikkahub.room.RoomRoundSummary
import me.rerere.rikkahub.room.RoomStanding
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.components.room.RoomThreadDecor
import me.rerere.rikkahub.ui.pages.chat.AutoCompactionMessageGroup
import me.rerere.rikkahub.ui.pages.chat.rememberByReference
import kotlin.uuid.Uuid

/**
 * What a room's transcript shows besides the messages themselves: each blind vote's tally, the
 * side talk he opened, where the room stands and under which row, the settled round's closing
 * line and the line under it, lone dissents, changed minds, how each "agrees" came about, the
 * "Since you left" card, how tall a long reply shows before it folds, and each row's connector
 * and fold. Only a room has one ([rememberRoomListState] is null in a 1:1 chat).
 */
internal class RoomListState(
    val roster: RoomRoster,
    /** Each blind vote's tally, keyed by the round's last answer (its id as text). */
    val decideTallies: Map<String, RoomDecide.Tally>,
    /** The side talk he opened, by its first message. */
    val sideTalkOpened: SnapshotStateMap<Uuid, Boolean>,
    /** Where the room stands, when it shows; [standingAt] is the row it shows under (-1: none). */
    val standing: RoomStanding?,
    val standingAt: Int,
    /** The settled round's closing line; null while a round runs, and in a chat room. */
    val closing: RoomRoundSummary?,
    /** Under the closing line: who agrees, on how many makers and sources. */
    val roundLine: RoomRoundLine?,
    private val sumUpAskedState: MutableState<String?>,
    /** Each round's lone dissent, by the reply that carries it. */
    val dissents: Map<Uuid, Uuid>,
    /** Each changed mind, by the reply that carries its line. */
    val mindChanges: Map<Uuid, RoomMindChange.Mark>,
    /** How each "agrees" came about. */
    val agreements: Map<String, RoomAgreement>,
    /** "Since you left"; null when nothing came while he was away, and in an aside. */
    val catchUpCard: RoomCatchUpCard?,
    /** How tall a long reply shows before it folds. */
    val foldHeight: Dp,
    /** Each row's hand-off connector and side-talk fold, in list order. */
    val threadDecor: List<RoomThreadDecor>,
) {
    /** The round (by its anchor) he asked to have summed up: its standing then shows. */
    var sumUpAsked: String? by sumUpAskedState
}

/** Rooms: the links a reply's search and research results carry (what its "Sources" chip lists). */
private fun roomToolLinks(message: UIMessage): List<String> =
    me.rerere.rikkahub.ui.components.message.collectToolCitationSources(message.parts).map { it.url }

/**
 * The transcript's room state ([RoomListState]), worked out where the list used to work it out,
 * with the same keys, and its effects: the soft tick when a round settles, and the first drag
 * putting the "Since you left" card away. Null when [roomRoster] is (a 1:1 chat).
 */
@Composable
internal fun rememberRoomListState(
    conversation: Conversation,
    displayGroups: List<AutoCompactionMessageGroup>,
    roomRoster: RoomRoster?,
    roomPresence: RoomPresence,
    loading: Boolean,
    roomSocial: Boolean,
    roomClaims: List<RoomClaimEntity>,
    modelById: Map<Uuid, Model>,
    roomCatchUp: RoomCatchUpVisit?,
    state: LazyListState,
    settings: Settings,
    onRoomCatchUpDone: () -> Unit,
): RoomListState? {
    // M7e - rooms: each blind vote's tally, keyed by the round's last answer.
    val decideTallies = rememberByReference(conversation.messageNodes) {
        if (roomRoster == null) emptyMap() else me.rerere.rikkahub.room.RoomDecide.tallies(conversation.currentMessages)
    }
    // Rooms: hand-off connectors and folded side talk. Only the running round's talk is live:
    // what follows its owner message (the round's anchor, else the owner's latest message).
    val sideTalkOpened = remember(conversation.id) { androidx.compose.runtime.mutableStateMapOf<Uuid, Boolean>() }
    val roomRoundRunning = roomRoster != null && (roomPresence.active || loading)
    val roomLiveFrom = if (!roomRoundRunning) {
        Int.MAX_VALUE
    } else {
        roomPresence.anchorId?.let { anchor -> displayGroups.indexOfFirst { it.displayMessage.id == anchor } }?.takeIf { it >= 0 }
            ?: displayGroups.indexOfLast { me.rerere.rikkahub.room.RoomAside.opensRound(it.displayMessage) }
    }
    val roomLiveIds = roomPresence.streamingMessageIds
    // Rooms: where the room stands, under the last reply of the round it describes; only when they
    // really disagree, or once he asked for a sum-up of that round.
    val roomSumUpAskedState = remember(conversation.id) { mutableStateOf<String?>(null) }
    val roomSumUpAsked by roomSumUpAskedState
    val roomStanding = remember(conversation.messageNodes, conversation.roomConfig.standing, roomRoster, roomSumUpAsked, roomSocial) {
        conversation.roomConfig.standing?.takeIf { standing ->
            roomRoster != null && !roomSocial && me.rerere.rikkahub.ui.components.room.roomStandingShows(
                standing,
                summedUp = roomSumUpAsked == standing.anchorId ||
                    me.rerere.rikkahub.room.RoomSumUp.summedUp(conversation.currentMessages, standing.anchorId),
            )
        }
    }
    val roomNames = remember(roomRoster) { roomRoster?.members?.associate { it.id to it.name }.orEmpty() }
    // Rooms: once a round settles, one quiet closing line under it (none while one runs).
    val roomClosing = remember(
        conversation.messageNodes,
        conversation.roomConfig.lastRound,
        conversation.roomConfig.standing,
        roomRoster,
        roomRoundRunning,
        roomSocial,
    ) {
        // A chat room has no closing line (nor its chips and round line): it is a chat, not a meeting.
        if (roomRoster == null || roomRoundRunning || roomSocial) {
            null
        } else {
            me.rerere.rikkahub.room.RoomRoundSummary.of(
                conversation.roomConfig.lastRound,
                conversation.currentMessages,
                roomRoster.hostId,
                standing = conversation.roomConfig.standing,
                names = roomNames,
            )
        }
    }?.takeIf { !roomPresence.continueOffer && !roomPresence.needsYou && conversation.roomConfig.teamTask?.active != true }
    // Rooms (C1): each round's lone dissent (its reply never folds and says "dissents"), and how
    // each "agrees" came about. Read again as messages come and go and when a round ends, not on
    // every streamed chunk (the sources mean parsing search results).
    val roomDissents = remember(conversation.messageNodes.size, roomRoundRunning, conversation.roomConfig.standing, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            me.rerere.rikkahub.room.RoomDissent.marks(conversation.currentMessages, roomRoster.hostId, conversation.roomConfig.standing, roomNames)
        }
    }
    // Rooms (C2): each changed mind, by the reply that carries its line ("Vera changed their mind").
    val roomMindChanges = remember(conversation.messageNodes.size, roomRoundRunning, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            me.rerere.rikkahub.room.RoomMindChange.marks(conversation.currentMessages, roomRoster.hostId)
        }
    }
    // Kept per round: a new message reads only its own round, not the whole transcript.
    val roomAgreementCache = remember(conversation.id) { me.rerere.rikkahub.room.RoomAgreementCache() }
    val roomAgreements = remember(conversation.messageNodes.size, roomRoundRunning, roomClaims, roomRoster) {
        if (roomRoster == null) {
            emptyMap()
        } else {
            roomAgreementCache.agreements(conversation.currentMessages, roomRoster.hostId, roomClaims, ::roomToolLinks)
        }
    }
    // Rooms: the round's line under the closing line: who agrees, on how many makers and sources.
    val roomRoundLine = remember(roomClosing, roomClaims, modelById) {
        val closing = roomClosing ?: return@remember null
        val hostId = roomRoster?.hostId ?: return@remember null
        val messages = conversation.currentMessages
        val sources = me.rerere.rikkahub.room.RoomIndependence.roundSources(messages, closing.anchorId, hostId, roomClaims, ::roomToolLinks)
        val round = messages.dropWhile { it.id != closing.anchorId }.drop(1)
        me.rerere.rikkahub.room.RoomRoundLine.of(
            agreeing = closing.agreeing,
            dissenter = closing.dissenter,
            // Only what a member wrote this round names its maker; a 👍 alone adds none.
            makerOf = me.rerere.rikkahub.room.RoomIndependence.writtenMaker(round, hostId) { modelId ->
                modelById[modelId]?.let { me.rerere.rikkahub.ui.components.room.ModelFamily.of(it.modelId, it.displayName)?.key }
            },
            sourcesOf = { sources[it].orEmpty() },
        )
    }
    // One soft tick when a round settles into that line (not when the chat opens on an old one).
    val settleHaptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
    var roomRoundSeen by remember(conversation.id) { mutableStateOf(false) }
    LaunchedEffect(roomRoundRunning) {
        if (roomRoundRunning) roomRoundSeen = true
    }
    LaunchedEffect(roomClosing) {
        if (me.rerere.rikkahub.room.RoomRoundSummary.settleBeat(roomRoundSeen, roomClosing)) {
            settleHaptics.tick()
            roomRoundSeen = false
        }
    }
    // Rooms (C4): "Since you left": what the room did while he was away, from this visit's mark.
    // Read again as messages come and go and when a round ends, not on every streamed chunk.
    val roomCatchUpCard = remember(
        roomCatchUp,
        conversation.messageNodes.size,
        roomRoundRunning,
        conversation.roomConfig.lastRound,
        conversation.roomConfig.standing,
        roomRoster,
    ) {
        val visit = roomCatchUp
        val roster = roomRoster
        if (visit == null || roster == null || conversation.roomConfig.asideOf != null) {
            null
        } else {
            me.rerere.rikkahub.room.RoomCatchUp.card(
                conversation.currentMessages,
                visit,
                roster.hostId,
                roomNames,
                conversation.roomConfig.lastRound,
                conversation.roomConfig.standing,
            )
        }
    }
    // His first scroll gesture puts it away.
    val latestCatchUpDone by rememberUpdatedState(onRoomCatchUpDone)
    LaunchedEffect(state, roomCatchUpCard != null) {
        if (roomCatchUpCard == null) return@LaunchedEffect
        state.interactionSource.interactions.first { it is androidx.compose.foundation.interaction.DragInteraction.Start }
        latestCatchUpDone()
    }
    val roomStandingAt = remember(displayGroups, roomStanding?.anchorId) {
        if (roomStanding == null) {
            -1
        } else {
            me.rerere.rikkahub.ui.components.room.roomStandingIndex(displayGroups.map { it.displayMessage }, roomStanding.anchorId)
        }
    }
    // Rooms: a long reply folds at about eight lines of text (its name sits above the fold).
    val roomFoldHeight = with(LocalDensity.current) {
        val line = MaterialTheme.typography.bodyLarge.lineHeight.takeIf { it.isSp } ?: 24.sp
        (line * settings.displaySetting.fontSizeRatio).toDp() * ROOM_FOLD_LINES
    }
    val threadDecor = remember(displayGroups, roomRoster, roomLiveFrom, roomLiveIds, sideTalkOpened.toMap(), roomDissents) {
        if (roomRoster == null) {
            emptyList()
        } else {
            me.rerere.rikkahub.ui.components.room.RoomThread.decorate(
                messages = displayGroups.map { it.displayMessage },
                liveFrom = roomLiveFrom,
                liveIds = roomLiveIds,
                opened = sideTalkOpened.filterValues { it }.keys,
                keep = roomDissents.keys,
            )
        }
    }
    if (roomRoster == null) return null
    return RoomListState(
        roster = roomRoster,
        decideTallies = decideTallies,
        sideTalkOpened = sideTalkOpened,
        standing = roomStanding,
        standingAt = roomStandingAt,
        closing = roomClosing,
        roundLine = roomRoundLine,
        sumUpAskedState = roomSumUpAskedState,
        dissents = roomDissents,
        mindChanges = roomMindChanges,
        agreements = roomAgreements,
        catchUpCard = roomCatchUpCard,
        foldHeight = roomFoldHeight,
        threadDecor = threadDecor,
    )
}

/** Rooms: a long reply folds at about this many lines of text. */
private const val ROOM_FOLD_LINES = 8
