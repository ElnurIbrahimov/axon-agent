package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.ConversationTitleRow
import me.rerere.rikkahub.data.db.entity.RoomClaimEntity
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.room.RoomClaimStore
import me.rerere.rikkahub.room.RoomComposerMode
import me.rerere.rikkahub.room.RoomModels
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.room.lastRoundSpeakers
import me.rerere.rikkahub.ui.components.ai.ModelListState
import me.rerere.rikkahub.ui.components.room.RoomActions
import me.rerere.rikkahub.ui.components.room.RoomComposerArm
import me.rerere.rikkahub.ui.components.room.RoomReplyTarget
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.pages.chat.ChatVM
import me.rerere.rikkahub.utils.navigateToChatPage
import kotlin.uuid.Uuid

/**
 * A room's state on the chat page, read on each pass of the page: who is in the room and how each
 * member shows ([roster] is null outside a room of two or more), what the composer has armed and
 * which reply it answers, the aside being taken or come back from, the model and thinking pickers
 * for everyone, and the board and claims read from their stores.
 *
 * The mutable pieces ([arm], [reply] and the pickers' flags) are the same objects for the whole
 * chat, so a send button that holds them stays the same while a reply streams.
 */
class RoomChatState internal constructor(
    /** The room's host: its own, else the chat's assistant (how a 1:1 chat shows before it becomes a room). */
    val hostId: Uuid,
    /** The host and the participants that still exist, in order. */
    val members: List<Assistant>,
    /** Assistants not in the room: the room sheet's Add list. */
    val candidates: List<Assistant>,
    /** What a member without a name is called. */
    val defaultMemberName: String,
    val roster: RoomRoster?,
    private val presenceState: State<RoomPresence>,
    /** The working member the owner is writing a note to. */
    val nudgeFor: MutableState<Uuid?>,
    /** The reply being taken aside, while its member choice is open. */
    val asideFor: MutableState<UIMessage?>,
    /** What a message's controls can do; null outside a room. */
    val actions: RoomActions?,
    /** The member the room model picker chooses for, when it is not for everyone ([modelForAll]). */
    val modelFor: MutableState<Uuid?>,
    val modelForAll: MutableState<Boolean>,
    /** The room's thinking picker is open. */
    val showReasoning: MutableState<Boolean>,
    val modelPicker: ModelListState,
    /** Opens the model picker for everyone in the room. */
    val openModelForAll: () -> Unit,
    /** The power armed from the chips above the composer; spent by the next send. */
    val arm: RoomComposerArm,
    /** The agent message the next send answers (swipe right on it). */
    val reply: MutableState<RoomReplyTarget?>,
    /** "Run as team task": arms a mode with its text in the composer; null outside a room. */
    val composerArm: ((RoomComposerMode, String) -> Unit)?,
    /** The "+" sheet's Model and Thinking, for everyone in the room; null outside a room. */
    val picks: RoomModels.Summary?,
    /** Finds a message of this chat by id, reading the latest messages when called. */
    val messageLookup: (Uuid) -> UIMessage?,
    /** Who spoke in the last round (ids as text); empty outside a room. */
    val speakers: List<String>,
    /** The room this chat is an aside of; null for any other chat. */
    val asideOf: Uuid?,
    private val asideRoomState: State<ConversationTitleRow?>,
    /** A member has replied in this aside, so Done (and Back) bring a line back to the room. */
    val asideReplied: Boolean,
    private val asideLeavingState: State<Boolean>,
    /** Done in an aside: back to its room, once. */
    val closeAside: () -> Unit,
    private val sheetVisibleState: State<Boolean>,
    /** The board's store; null when it is not available. */
    val taskStore: RoomTaskStore?,
    val boardTasks: List<RoomTaskEntity>,
    /** The claims' store; null when it is not available. */
    val claimStore: RoomClaimStore?,
    val claims: List<RoomClaimEntity>,
    val boardCounts: RoomBoardCounts,
    /** A chat room (his pick, else read from the room): it hides the work machinery. */
    val social: Boolean,
    /**
     * Crew (B7): in a 1:1 chat, the lead and its crew, for the crew-task card and the "Crew task"
     * chip; null in a crew chat (that is [roster]) or with no crew and no crew task open.
     */
    val crewRoster: RoomRoster? = null,
    /** A 1:1 chat whose lead has a crew member who can work: the "Crew task" chip is offered. */
    val crewCanWork: Boolean = false,
    /** A 1:1 crew task still open with its crew gone: the card offers End only ([CrewChat.OneToOneCrew.gone]). */
    val crewGone: Boolean = false,
) {
    val presence: RoomPresence get() = presenceState.value

    /** The room an aside came from; null while it is read, or once it was deleted. */
    val asideRoom: ConversationTitleRow? get() = asideRoomState.value

    /** Done was pressed: the aside is on its way back to its room. */
    val asideLeaving: Boolean get() = asideLeavingState.value

    /** The room sheet is open. */
    val sheetVisible: Boolean get() = sheetVisibleState.value

    /** He swiped right on [message]: the composer answers it ([swipeReply]). */
    fun replyTo(message: UIMessage) {
        reply.value = arm.swipeReply(message, hostId, reply.value)
    }
}

/**
 * He swiped right on [message] in a room hosted by [hostId], while the composer answers [current].
 * A private answer is answered privately: a whisper to its member is armed and no reply is kept.
 * Otherwise the reply takes a public mode's place; an armed whisper stays and the reply is
 * refused, so a private draft never goes to the whole room. Returns the reply the composer answers.
 */
internal fun RoomComposerArm.swipeReply(message: UIMessage, hostId: Uuid, current: RoomReplyTarget?): RoomReplyTarget? {
    val speaker = message.speakerId ?: hostId
    // Replying to a private answer stays private.
    if (RoomProjection.whisperFor(message, hostId) != null) {
        arm(RoomComposerMode.Whisper(speaker))
        return null
    }
    // A reply takes a public mode's place (one bar above the composer); an armed
    // whisper stays, so the private draft never goes to the whole room.
    if (!yieldToReply()) return current
    return RoomReplyTarget(
        messageId = message.id,
        speakerId = speaker,
        snippet = message.toText().replace('\n', ' ').take(120),
    )
}

/**
 * The room's state for the chat page ([RoomChatState]). Called once per pass, where the page
 * used to build these one by one; every piece keeps its own remember keys.
 */
@Composable
internal fun rememberRoomChatState(
    conversation: Conversation,
    setting: Settings,
    vm: ChatVM,
    inputState: ChatInputState,
    navController: Navigator,
    scope: CoroutineScope,
    conversationDao: ConversationDAO,
): RoomChatState {
    // audit/rooms P4 - room surface state. Membership is derived, never stored twice: the roster
    // is (host + participants), and the host falls back to the conversation's own assistant -
    // which is exactly how a plain 1:1 chat appears in the sheet before it becomes a room.
    val roomHostId = conversation.roomHostId ?: conversation.assistantId
    val roomMemberIds = remember(roomHostId, conversation.participants) {
        RoomScheduler.members(roomHostId, conversation.participants)
    }
    val roomMembers = remember(roomMemberIds, setting.assistants) {
        val byId = setting.assistants.associateBy { it.id }
        roomMemberIds.mapNotNull { byId[it] }
    }
    // Rooms: each member's name and colour for the transcript and the composer.
    val roomDark = me.rerere.rikkahub.ui.theme.LocalDarkMode.current
    val defaultMemberName = stringResource(R.string.assistant_page_default_assistant)
    val roomRoster = remember(conversation.roomMode, roomHostId, roomMemberIds, setting.assistants, roomDark, defaultMemberName) {
        if (conversation.roomMode.isRoom && roomMemberIds.size > 1) {
            me.rerere.rikkahub.ui.components.room.RoomRoster.of(roomHostId, roomMemberIds, setting.assistants, roomDark, defaultMemberName)
        } else {
            null
        }
    }
    val roomPresence = vm.roomPresence.collectAsStateWithLifecycle()
    // Rooms: the working member the owner is writing a note to.
    val roomNudgeForState = remember(conversation.id) { mutableStateOf<Uuid?>(null) }
    var roomNudgeFor by roomNudgeForState
    // Rooms (C3): the reply being taken aside, while its member choice is open.
    val roomAsideForState = remember(conversation.id) { mutableStateOf<me.rerere.ai.ui.UIMessage?>(null) }
    var roomAsideFor by roomAsideForState
    // Rooms: what a message's controls can do (ask another member, nudge, split decisions).
    val goWithText = stringResource(R.string.room_split_go_with_text)
    val settleText = stringResource(R.string.room_split_settle_text)
    val hearOutText = stringResource(R.string.room_hear_out)
    // Rooms (C3): asides reported by lines here that were deleted since: their line has no "open".
    // Outside a room there are none, and keying on the nodes would compare the whole chat each tick.
    val asideLineIds = if (conversation.roomMode.isRoom) {
        remember(conversation.messageNodes) { me.rerere.rikkahub.room.RoomAside.asidesIn(conversation.currentMessages) }
    } else {
        emptySet()
    }
    val goneAsides by androidx.compose.runtime.produceState(emptySet<Uuid>(), asideLineIds) {
        value = if (asideLineIds.isEmpty()) {
            emptySet()
        } else {
            runCatching {
                val kept = conversationDao.getTitlesByIds(asideLineIds.map { it.toString() }).mapTo(HashSet()) { it.id }
                asideLineIds.filterTo(HashSet()) { it.toString() !in kept }
            }.onFailure { android.util.Log.w("ChatPage", "asides unreadable", it) }.getOrDefault(emptySet())
        }
    }
    // No aside of an aside.
    val canTakeAside = me.rerere.rikkahub.room.RoomAside.canTakeAside(conversation.roomConfig)
    val roomActions = remember(roomRoster, vm, hearOutText, canTakeAside, goneAsides) {
        if (roomRoster == null) {
            null
        } else {
            me.rerere.rikkahub.ui.components.room.RoomActions(
                askAs = { message, member -> vm.askRoomMemberInstead(message, member) },
                nudge = { member -> roomNudgeFor = member },
                decide = { message, member, gist ->
                    vm.markRoomSplit(message.id, member.toString())
                    vm.handleMessageSend(listOf(UIMessagePart.Text(goWithText.replace("%1\$s", gist))), replyTo = member)
                },
                settle = { message, members ->
                    vm.markRoomSplit(message.id, "settle")
                    val names = members.mapNotNull { roomRoster.peer(it)?.name }.joinToString(" ") { "@$it" }
                    vm.handleMessageSend(listOf(UIMessagePart.Text("$names " + settleText)))
                },
                sumUp = { vm.sumUpRoom() },
                // A plain message from him ("Hear Vera out"), tagged so Vera makes her case first.
                hearOut = { member ->
                    roomRoster.peer(member)?.let { peer ->
                        vm.handleMessageSend(listOf(UIMessagePart.Text(hearOutText.replace("%1\$s", peer.name))), replyTo = member, hearOut = true)
                    }
                },
                explainChange = { messageId -> vm.explainRoomMindChange(messageId) },
                takeAside = if (canTakeAside) ({ message -> roomAsideFor = message }) else null,
                // Checked at the tap too: never open an aside that is gone.
                openAside = { aside ->
                    scope.launch {
                        val there = runCatching { conversationDao.getTitlesByIds(listOf(aside.toString())).isNotEmpty() }
                            .getOrDefault(false)
                        if (there) navigateToChatPage(navController, aside)
                    }
                },
                goneAsides = goneAsides,
            )
        }
    }
    val roomModelForState = remember { mutableStateOf<Uuid?>(null) }
    var roomModelFor by roomModelForState
    // Rooms: the power armed from the chips above the composer (a whisper names its member).
    // Spent by the next send; leaving the room drops it.
    val roomArm = remember(conversation.id) { me.rerere.rikkahub.ui.components.room.RoomComposerArm() }
    // Rooms: the agent message the next send answers (swipe right on it).
    val roomReplyToState = remember(conversation.id) {
        mutableStateOf<me.rerere.rikkahub.ui.components.room.RoomReplyTarget?>(null)
    }
    var roomReplyTo by roomReplyToState
    // Rooms: "Run as team task" arms Team task with the goal in the composer (it never sends).
    val roomComposerArm: ((me.rerere.rikkahub.room.RoomComposerMode, String) -> Unit)? = if (roomRoster != null) {
        { mode, text ->
            inputState.editingMessage = null
            inputState.setMessageText(text)
            roomReplyTo = null
            roomArm.arm(mode)
        }
    } else {
        null
    }
    // Rooms: the "+" sheet's Model and Thinking apply to everyone in the room. Read from the
    // stored settings, as the engine reads each member's model.
    val roomStoredSettings by vm.settings.collectAsStateWithLifecycle()
    val roomPicks = remember(roomRoster, conversation.roomConfig, roomMembers, roomStoredSettings) {
        if (roomRoster == null) {
            null
        } else {
            me.rerere.rikkahub.room.RoomModels.summary(conversation.roomConfig, roomMembers.map { it.id }, roomStoredSettings)
        }
    }
    // The room model picker is open for everyone (else for [roomModelFor] alone).
    val roomModelForAllState = remember { mutableStateOf(false) }
    var roomModelForAll by roomModelForAllState
    val showRoomReasoningState = remember { mutableStateOf(false) }
    val roomModelPicker = me.rerere.rikkahub.ui.components.ai.rememberModelListState(
        modelId = if (roomModelForAll) (roomPicks?.model as? me.rerere.rikkahub.room.RoomModels.Pick.One)?.model?.id else null,
        providers = setting.providers,
        type = me.rerere.ai.provider.ModelType.CHAT,
    )
    val openRoomModelForAll: () -> Unit = {
        roomModelFor = null
        roomModelForAll = true
        roomModelPicker.open()
    }
    // One stable function for the whole chat: it reads the latest messages when called, so a
    // streaming update does not change the value and redraw the list under it.
    val latestNodes by androidx.compose.runtime.rememberUpdatedState(conversation.messageNodes)
    val roomMessageLookup: (Uuid) -> me.rerere.ai.ui.UIMessage? = remember {
        { id -> latestNodes.firstNotNullOfOrNull { node -> node.messages.firstOrNull { it.id == id } } }
    }
    val roomCandidates = remember(roomMemberIds, setting.assistants) {
        // Crew members are not asked in by hand: they work for their lead.
        setting.assistants.filterNot { candidate -> roomMemberIds.contains(candidate.id) || candidate.isCrewMember() }
    }
    // Who spoke in the last round, read from the transcript (no VM plumbing to go stale). Rooms only.
    val roomSpeakers = if (conversation.roomMode.isRoom) {
        remember(conversation.messageNodes) { conversation.currentMessages.lastRoundSpeakers().map { it.toString() } }
    } else {
        emptyList()
    }
    // Rooms (C3): an aside of a room. Its title says who is in it and where it came from; Done
    // (and Back, once a member has replied) brings one line back to the room and returns there.
    val asideOf = conversation.roomConfig.asideOf
    // Whether the room lookup has finished: a null room then means it was deleted, not unread yet.
    var asideRoomChecked by remember(asideOf) { mutableStateOf(false) }
    val asideRoomState = androidx.compose.runtime.produceState<me.rerere.rikkahub.data.db.dao.ConversationTitleRow?>(null, asideOf) {
        value = asideOf?.let { room ->
            runCatching { conversationDao.getTitlesByIds(listOf(room.toString())).firstOrNull() }
                .onFailure { android.util.Log.w("ChatPage", "aside: room unreadable", it) }
                .getOrNull()
        }
        asideRoomChecked = true
    }
    val asideRoom by asideRoomState
    val asideReplied = remember(asideOf, conversation.messageNodes) {
        asideOf != null && me.rerere.rikkahub.room.RoomAside.memberReplies(conversation.currentMessages).isNotEmpty()
    }
    // Once per close: a second Done, or Done then Back, while leaving does nothing.
    val asideLeavingState = remember(conversation.id) { mutableStateOf(false) }
    var asideLeaving by asideLeavingState
    val closeAside: () -> Unit = {
        val room = conversation.roomConfig.asideOf
        when {
            room == null || asideLeaving -> Unit
            asideRoom != null -> {
                asideLeaving = true
                if (asideReplied) vm.closeRoomAside()
                // Back to the room when it is right below, else the room takes the aside's place
                // (an aside opened on its own would otherwise leave Back nowhere to go).
                val roomKey = room.toString()
                navController.leaveTo(me.rerere.rikkahub.Screen.Chat(id = roomKey)) { (it as? me.rerere.rikkahub.Screen.Chat)?.id == roomKey }
            }
            // A room deleted since has nothing to go back to. Not latched: nothing was left.
            asideRoomChecked -> navController.popBackStack()
            // Still looking the room up: nothing happens, and the next tap goes.
            else -> Unit
        }
    }
    val roomSheetVisible = vm.roomSheetVisible.collectAsStateWithLifecycle()
    // The board, read straight from the store instead of through the VM:
    // it is an observed query, and a VM field would be a second copy that can go stale between
    // rounds. Null when the store is not available (preview, or a build without the binding).
    val roomTaskStore = remember {
        runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.room.RoomTaskStore>()
        }.getOrNull()
    }
    // One subscription per chat: the flow built inline was a new query on every streamed chunk.
    val roomBoardFlow = remember(roomTaskStore, conversation.id) { roomTaskStore?.board(conversation.id.toString()) }
    val roomBoardTasks = roomBoardFlow
        ?.collectAsStateWithLifecycle(initialValue = emptyList())
        ?.value
        .orEmpty()
    val roomClaimStore = remember {
        runCatching {
            org.koin.java.KoinJavaComponent.getKoin()
                .get<me.rerere.rikkahub.room.RoomClaimStore>()
        }.onFailure { android.util.Log.w("ChatPage", "room claims unavailable", it) }.getOrNull()
    }
    val roomClaimsFlow = remember(roomClaimStore, conversation.id) { roomClaimStore?.claims(conversation.id.toString()) }
    val roomClaims = roomClaimsFlow
        ?.collectAsStateWithLifecycle(initialValue = emptyList())
        ?.value
        .orEmpty()
    val roomBoardCounts = remember(roomBoardTasks) {
        RoomBoardCounts.of(roomBoardTasks)
    }
    // Crew (B7): a 1:1 chat with a lead whose crew can work, or one with a crew task still open,
    // shows the crew-task card (its questions and "Carry on") and the "Crew task" chip.
    val crewTaskOpen = conversation.roomConfig.teamTask?.active == true
    val oneToOneCrew = remember(conversation.roomMode, crewTaskOpen, conversation.assistantId, setting.assistants) {
        CrewChat.oneToOne(conversation, setting.assistants.firstOrNull { it.id == conversation.assistantId }, setting.assistants)
    }
    val crewRoster = remember(oneToOneCrew, conversation.assistantId, setting.assistants, roomDark, defaultMemberName) {
        if (oneToOneCrew.cardIds.isEmpty()) {
            null
        } else {
            me.rerere.rikkahub.ui.components.room.RoomRoster.of(conversation.assistantId, oneToOneCrew.cardIds, setting.assistants, roomDark, defaultMemberName)
        }
    }
    // N3 - a chat room (his pick, else read from the room) hides the work machinery.
    val roomSocial = remember(conversation.roomConfig) {
        conversation.roomConfig.kindOf() == me.rerere.rikkahub.room.RoomKind.SOCIAL
    }
    return RoomChatState(
        hostId = roomHostId,
        members = roomMembers,
        candidates = roomCandidates,
        defaultMemberName = defaultMemberName,
        roster = roomRoster,
        presenceState = roomPresence,
        nudgeFor = roomNudgeForState,
        asideFor = roomAsideForState,
        actions = roomActions,
        modelFor = roomModelForState,
        modelForAll = roomModelForAllState,
        showReasoning = showRoomReasoningState,
        modelPicker = roomModelPicker,
        openModelForAll = openRoomModelForAll,
        arm = roomArm,
        reply = roomReplyToState,
        composerArm = roomComposerArm,
        picks = roomPicks,
        messageLookup = roomMessageLookup,
        speakers = roomSpeakers,
        asideOf = asideOf,
        asideRoomState = asideRoomState,
        asideReplied = asideReplied,
        asideLeavingState = asideLeavingState,
        closeAside = closeAside,
        sheetVisibleState = roomSheetVisible,
        taskStore = roomTaskStore,
        boardTasks = roomBoardTasks,
        claimStore = roomClaimStore,
        claims = roomClaims,
        boardCounts = roomBoardCounts,
        social = roomSocial,
        crewRoster = crewRoster,
        crewCanWork = oneToOneCrew.canWork,
        crewGone = oneToOneCrew.gone,
    )
}
