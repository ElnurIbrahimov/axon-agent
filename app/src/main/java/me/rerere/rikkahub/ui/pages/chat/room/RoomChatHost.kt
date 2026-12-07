package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.viewModelScope
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.service.isForkTitle
import me.rerere.rikkahub.ui.components.message.tools.prettyModelName
import me.rerere.rikkahub.ui.components.room.LocalRoomActions
import me.rerere.rikkahub.ui.components.room.LocalRoomComposer
import me.rerere.rikkahub.ui.components.room.LocalRoomMessageLookup
import me.rerere.rikkahub.ui.components.room.LocalRoomPresence
import me.rerere.rikkahub.ui.components.room.LocalRoomRoster
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.hooks.LocalMotionHeld
import me.rerere.rikkahub.ui.pages.chat.ChatVM
import me.rerere.rikkahub.utils.navigateToChatPage

/*
 * The room's parts of the chat page: the dialogs, sheets and pickers it opens, its title in the
 * top bar, the strip and the bars above the composer, and the locals the transcript reads. In a
 * 1:1 chat only the room sheet can show (adding a second assistant is how a chat becomes a room).
 * The page decides where each goes; the state is RoomChatState.
 */

/**
 * The member choice for taking a reply aside, the note to a working member, and the room's
 * haptics. Placed where the page placed them, so their order among the page's dialogs holds.
 */
@Composable
internal fun RoomChatDialogs(room: RoomChatState, vm: ChatVM, navController: Navigator, scope: CoroutineScope) {
    val toaster = LocalToaster.current
    val resources = LocalResources.current
    room.asideFor.value?.let { reply ->
        val roster = room.roster
        if (roster == null) {
            room.asideFor.value = null
        } else {
            val asideFailed = stringResource(R.string.room_aside_failed)
            me.rerere.rikkahub.ui.components.room.RoomAsidePicker(
                roster = roster,
                speaker = reply.speakerId ?: roster.hostId,
                onStart = { members ->
                    room.asideFor.value = null
                    val together = me.rerere.rikkahub.room.RoomAside.names(
                        members.mapNotNull { roster.peer(it)?.name },
                        resources.getString(R.string.room_list_separator),
                    )
                    val title = resources.getString(R.string.room_aside_title, together)
                    scope.launch {
                        val aside = vm.takeRoomAside(reply, members, title)
                        if (aside != null) navigateToChatPage(navController, aside) else toaster.show(asideFailed, type = ToastType.Error)
                    }
                },
                onDismiss = { room.asideFor.value = null },
            )
        }
    }
    room.nudgeFor.value?.let { member ->
        val peer = room.roster?.peer(member)
        if (peer == null) {
            room.nudgeFor.value = null
        } else {
            val sentText = stringResource(R.string.room_nudge_sent, peer.name)
            val lateText = stringResource(R.string.room_nudge_late, peer.name)
            me.rerere.rikkahub.ui.components.room.NudgeDialog(
                peer = peer,
                onSend = { text ->
                    val taken = vm.nudgeRoomMember(member, text)
                    room.nudgeFor.value = null
                    toaster.show(if (taken) sentText else lateText)
                },
                onDismiss = { room.nudgeFor.value = null },
            )
        }
    }
    if (room.roster != null) me.rerere.rikkahub.ui.components.room.RoomHaptics(room.presence)
}

/** The room sheet, the model picker for one member or everyone, and the room's thinking picker. */
@Composable
internal fun RoomChatSheets(room: RoomChatState, conversation: Conversation, setting: Settings, vm: ChatVM) {
    // audit/rooms P4 - the room sheet. Opened from the top bar (rooms) or the drawer row (any
    // chat: adding a second assistant is how a 1:1 becomes a room).
    if (room.sheetVisible) {
        RoomSettingsSheet(
            mode = conversation.roomMode,
            members = room.members,
            hostId = room.hostId,
            available = room.candidates,
            onModeChange = vm::setRoomMode,
            onAdd = vm::addRoomMember,
            onRemove = vm::removeRoomMember,
            onHostChange = vm::setRoomHost,
            boardTasks = room.boardTasks,
            boardMemberNames = remember(room.members, room.candidates, room.defaultMemberName) {
                (room.members + room.candidates).associate {
                    it.id.toString() to me.rerere.rikkahub.room.RoomText.memberName(it.name, room.defaultMemberName)
                }
            },
            onDropTask = { taskId ->
                room.taskStore?.let { store ->
                    // Fire-and-forget: the board is an observed query, so the row disappears on its
                    // own when the write lands. No local state to keep in sync.
                    vm.viewModelScope.launch { store.drop(taskId) }
                }
            },
            boardClaims = room.claims,
            onWithdrawClaim = { claimId ->
                room.claimStore?.let { store ->
                    vm.viewModelScope.launch { store.withdraw(conversation.id.toString(), claimId, member = null) }
                }
            },
            onEndRoom = {
                vm.setRoomMode(RoomMode.NONE)
                vm.dismissRoomSheet()
            },
            onDismiss = vm::dismissRoomSheet,
            config = conversation.roomConfig,
            onConfigChange = vm::updateRoomConfig,
            roster = room.roster,
            modelNameOf = { id -> id?.let { setting.findModelById(it) }?.let { prettyModelName(it.displayName, it.modelId) } },
            onPickModel = { member ->
                room.modelFor.value = member
                room.modelForAll.value = false
                room.modelPicker.open()
            },
            onColour = vm::setAgentAccent,
            spentToday = me.rerere.rikkahub.ui.components.message.formatCost(
                conversation.roomConfig.spentToday(java.time.LocalDate.now().toString()).usd
            ),
        )
    }
    // Rooms: a model for one member, or for everyone, in this room only.
    me.rerere.rikkahub.ui.components.ai.ModelListSheet(
        state = room.modelPicker,
        onSelect = { model ->
            if (room.modelForAll.value) {
                vm.setRoomModelForEveryone(model.id)
            } else {
                room.modelFor.value?.let { member ->
                    vm.updateRoomConfig { it.copy(models = it.models + (member.toString() to model.id.toString())) }
                }
            }
            room.modelPicker.close()
        },
    )
    // Rooms: the "+" sheet's Thinking, for everyone in the room.
    if (room.showReasoning.value) {
        me.rerere.rikkahub.ui.components.ai.ReasoningPicker(
            reasoningLevel = conversation.roomConfig.reasoningLevel ?: me.rerere.ai.core.ReasoningLevel.AUTO,
            onDismissRequest = { room.showReasoning.value = false },
            onUpdateReasoningLevel = { level -> vm.setRoomReasoning(level) },
            onEachOwn = {
                vm.setRoomReasoning(null)
                room.showReasoning.value = false
            },
        )
    }
}

/** The top bar's title in a room: the room itself (its faces, its name, what it is doing). */
@Composable
internal fun RoomChatTitle(
    room: RoomChatState,
    roster: RoomRoster,
    conversation: Conversation,
    vm: ChatVM,
    bigScreen: Boolean,
    drawerState: DrawerState,
    onOpenOptions: () -> Unit,
) {
    // On screen: the app in front, and no drawer over the faces.
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    me.rerere.rikkahub.ui.components.room.RoomTopBarTitle(
        chatTitle = conversation.title,
        purpose = conversation.roomConfig.purpose,
        roster = roster,
        presence = room.presence,
        visible = lifecycleState.isAtLeast(Lifecycle.State.RESUMED) && (bigScreen || !drawerState.isOpen),
        onOpenRoom = { vm.openRoomSheet() },
        onOpenOptions = onOpenOptions,
        onNudge = { member -> room.nudgeFor.value = member },
        isEphemeral = conversation.isEphemeral,
        isFork = isForkTitle(conversation.title),
        social = room.social,
    )
}

/** The top bar's title in an aside: "Aside · Rex, Vera", from the room it came from. */
@Composable
internal fun RoomChatAsideTitle(room: RoomChatState, onOpenOptions: () -> Unit) {
    me.rerere.rikkahub.ui.components.room.RoomAsideTitle(
        together = me.rerere.rikkahub.room.RoomAside.names(
            room.members.map { me.rerere.rikkahub.room.RoomText.memberName(it.name, room.defaultMemberName) },
            stringResource(R.string.room_list_separator),
        ),
        from = room.asideRoom?.title,
        onClick = onOpenOptions,
    )
}

/** Under the top bar: the strip of a room that has no second member yet. */
@Composable
internal fun ColumnScope.RoomWaitingStrip(room: RoomChatState, conversation: Conversation, vm: ChatVM) {
    // audit/rooms P4 - a room with no roster yet (one member) keeps the old strip under
    // the bar, in the same topBar slot so Scaffold measures it. An aside of one is not
    // a room waiting for members: its title already says who is in it.
    if (conversation.roomMode.isRoom && room.roster == null && room.asideOf == null) {
        RoomBar(
            members = room.members,
            lastRoundSpeakers = room.speakers,
            board = room.boardCounts,
            onClick = { vm.openRoomSheet() },
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .padding(bottom = 6.dp),
        )
    }
}

/**
 * Above the composer in a room: the team task's card, today's budget once it stops the room, and
 * the chips with the armed mode's bar, the reply bar or the To-line. [idle] is no reply running.
 */
@Composable
internal fun RoomComposerBars(
    room: RoomChatState,
    conversation: Conversation,
    vm: ChatVM,
    inputState: ChatInputState,
    idle: Boolean,
) {
    val roomRoster = room.roster
    // Rooms: today's budget, and who the draft goes to, above the composer.
    // Rooms: the team task, its plan and where it is.
    val teamTask = conversation.roomConfig.teamTask?.takeIf { it.active }
    if (roomRoster != null && teamTask != null) {
        val carryOn = stringResource(R.string.room_team_carry_on)
        me.rerere.rikkahub.ui.components.room.TeamTaskCard(
            task = teamTask,
            board = room.boardTasks,
            roster = roomRoster,
            idle = idle,
            onEnd = { vm.endTeamTask() },
            onCarryOn = { vm.handleMessageSend(listOf(UIMessagePart.Text(carryOn))) },
            onTaskOrChat = { partOfTask -> vm.answerRoomChatOrTask(partOfTask) },
        )
    }
    if (roomRoster != null && room.presence.budgetStop) {
        me.rerere.rikkahub.ui.components.room.RoomBudgetBar(
            capText = me.rerere.rikkahub.ui.components.message.formatCost(
                conversation.roomConfig.capUsd ?: me.rerere.rikkahub.room.RoomConfig.DEFAULT_DAILY_CAP_USD
            ),
            onRaise = { vm.raiseRoomBudget() },
            onOnce = { vm.allowRoomOnce() },
        )
    }
    // Rooms: the chips (Everyone · Decide · Whisper · Team task), then the armed mode's
    // bar, the reply bar or the To-line. Arming a mode and replying exclude each other.
    // (Only in rooms: reading the draft here redraws this bar on every keystroke.)
    if (roomRoster != null) {
        me.rerere.rikkahub.ui.components.room.RoomComposerHead(
            roster = roomRoster,
            config = conversation.roomConfig,
            social = room.social,
            messages = conversation.currentMessages,
            allowedOnce = room.presence.allowedOnce,
            draft = inputState.textContent.text.toString(),
            armed = room.arm.mode,
            onArm = { mode ->
                room.reply.value = null
                room.arm.arm(mode)
            },
            onDisarm = room.arm::disarm,
            reply = room.reply.value,
            onClearReply = { room.reply.value = null },
            onPick = { peer ->
                // Picking a recipient rewrites the draft's leading mentions.
                inputState.setMessageText(
                    me.rerere.rikkahub.room.RoomText.readdress(
                        draft = inputState.textContent.text.toString(),
                        members = roomRoster.members.map { it.id },
                        names = roomRoster.members.associate { it.id to it.name },
                        recipient = peer?.name,
                    ),
                )
            },
        )
    }
}

/**
 * The room's locals for the transcript: who is in the room, who is working, what the composer and
 * a message's controls can do, and the faces held still under the open drawer.
 */
@Composable
internal fun ProvideRoomLocals(
    room: RoomChatState,
    bigScreen: Boolean,
    drawerState: DrawerState,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalRoomRoster provides room.roster,
        LocalRoomPresence provides room.presence,
        LocalRoomComposer provides room.composerArm,
        LocalRoomActions provides room.actions,
        LocalRoomMessageLookup provides room.messageLookup,
        // Rooms: under the open drawer the list's faces (a member still writing) hold still.
        LocalMotionHeld provides
            (LocalMotionHeld.current || (room.roster != null && !bigScreen && drawerState.isOpen)),
        content = content,
    )
}
