package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.ui.components.room.RoomBetween
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.components.room.RoomRun
import me.rerere.rikkahub.ui.components.room.RoomThreadConnector
import me.rerere.rikkahub.ui.components.room.SideTalk
import me.rerere.rikkahub.ui.components.room.SwipeToReply
import me.rerere.rikkahub.ui.components.room.roomRunOf
import me.rerere.rikkahub.ui.components.room.showsLiveTray
import me.rerere.rikkahub.ui.pages.chat.AutoCompactionMessageGroup
import me.rerere.rikkahub.ui.pages.chat.ChatRows
import me.rerere.rikkahub.ui.pages.chat.swipeReplyPeer
import me.rerere.rikkahub.ui.pages.chat.turnGap
import kotlin.uuid.Uuid

/*
 * A crew chat's rows in the chat's transcript ([crewItems]): a member's message beside its face,
 * the side-talk fold above it, the tally and standing under it, the swipe to reply, an aside's
 * line, and the list's crew items (the closing line, the asides' lines after it, the live tray and
 * the hand-off cap). ChatList picks these rows or a 1:1 chat's plain ones once per list.
 */

/**
 * A crew chat's message rows (ChatList's transcriptItems picks them for a crew chat). A member's
 * messages one after another, moments apart, are one run: its face and name show on the first
 * only. Side talk folds under its header, a hand-off draws its connector, a member's finished
 * message swipes right to reply, and a blind vote's tally and the round's standing sit under their
 * row. [rows] draws what a 1:1 chat's rows draw too.
 */
internal fun LazyListScope.crewItems(
    list: RoomListState,
    rows: ChatRows,
    presence: RoomPresence,
    onReplyTo: ((UIMessage) -> Unit)?,
    assistantFor: (UIMessage) -> Assistant?,
    conversationId: String,
) {
    val roster = list.roster
    itemsIndexed(
        items = rows.listed,
        key = { _, group -> group.id },
        // A user bubble is recycled for a user bubble, a reply for a reply, on fast flings.
        contentType = { _, group -> group.terminalNode.currentMessage.role },
    ) { index, group ->
        val node = group.terminalNode
        // Anything shown between two of a member's messages (a fold row, a folded message, a date
        // line, the new-replies line, a vote's tally or the round's standing under the one above)
        // starts a new run.
        val previousGroup = rows.all.getOrNull(index - 1)
        val run = roomRunOf(
            previous = previousGroup?.displayMessage,
            current = group.displayMessage,
            between = RoomBetween(
                foldRow = list.threadDecor.getOrNull(index)?.foldHeader != null,
                previousFolded = list.threadDecor.getOrNull(index - 1)?.folded == true,
                dateLine = rows.datedAt(index),
                newReplies = rows.newRepliesAt(group),
                cardUnderPrevious = previousGroup?.terminalNode?.currentMessage?.id?.toString()
                    ?.let { it in list.decideTallies } == true ||
                    (list.standing != null && list.standingAt >= 0 && list.standingAt == index - 1),
            ),
        )
        val decor = list.threadDecor.getOrNull(index)
        val folded = decor?.folded == true
        val askedInk = decor?.askedBy?.let { roster.peer(it)?.ink?.ink }
        val replierInk = if (askedInk != null) roster.peer(group.displayMessage.speakerId)?.ink?.ink else null
        rows.Frame(
            scope = this,
            group = group,
            top = if (folded) {
                0.dp
            } else if (askedInk != null) {
                HANDOFF_GAP
            } else if (run == RoomRun.FOLLOWS) {
                ROOM_CONTINUATION_GAP
            } else {
                turnGap(previous = previousGroup?.displayMessage?.role, current = group.displayMessage.role)
            },
            modifier = if (folded) {
                Modifier
            } else {
                with(RoomThreadConnector) { Modifier.connector(askedInk, replierInk) }
            },
        ) {
            rows.NewReplies(group)
            decor?.foldHeader?.let { talk -> RoomSideTalkHeader(talk = talk, list = list) }
            if (!folded) rows.Dates(index, group)
            if (RoomAside.isLine(group.displayMessage)) {
                rows.AsideLine(group)
            } else if (!folded) {
                rows.Selectable(group) {
                    val replySpeaker = if (onReplyTo == null) {
                        null
                    } else {
                        swipeReplyPeer(node.currentMessage, roster, presence.streamingMessageIds)
                    }
                    SwipeToReply(
                        enabled = replySpeaker != null,
                        label = replySpeaker?.let { stringResource(R.string.room_reply_to, it.name) }.orEmpty(),
                        ink = replySpeaker?.ink?.ink ?: Color.Unspecified,
                        onReply = { onReplyTo?.invoke(node.currentMessage) },
                    ) {
                        val messageModel = rows.modelOf(node.currentMessage)
                        // A held reply shown at its turn types in (it is not streaming).
                        val typingIn = node.currentMessage.id in presence.typingIn
                        // Every member still writing shows its own live face.
                        val messageLoading = rows.loading && node.currentMessage.id in presence.streamingMessageIds && !typingIn
                        // A member's message beside its face, folded when long.
                        RoomMessageRow(
                            list = list,
                            message = group.displayMessage,
                            run = run,
                            model = messageModel,
                            loading = messageLoading,
                            typingIn = typingIn,
                            assistantFor = assistantFor,
                        ) {
                            rows.message(index, node, group, messageModel, messageLoading, typingIn)
                        }
                    }
                }
            }
            // A blind vote's tally, and where the round left things.
            if (!folded) {
                RoomRowFooter(
                    list = list,
                    messageId = node.currentMessage.id,
                    index = index,
                    conversationId = conversationId,
                )
            }
        }
    }
}

/** Above a run of side talk: who is talking and how much; a tap opens or folds it. */
@Composable
internal fun RoomSideTalkHeader(talk: SideTalk, list: RoomListState) {
    val held = talk.live || talk.pinned
    val open = held || list.sideTalkOpened[talk.key] == true
    me.rerere.rikkahub.ui.components.room.SideTalkRow(
        talk = talk,
        roster = list.roster,
        open = open,
        live = talk.live,
        onToggle = { if (!held) list.sideTalkOpened[talk.key] = !open },
    )
}

/**
 * A room message drawn by [content]: a member's beside the gutter that holds its face (the model
 * is long-press info on the face or the name), someone no longer in the room with an empty gutter
 * and its name, his own as it is. A long chime-in, hand-off or team step folds at about eight
 * lines; the host's answer never folds, nor does a lone dissent. [run] says whether this message
 * starts its member's run; [loading] and [typingIn] whether it is still being written.
 */
@Composable
internal fun RoomMessageRow(
    list: RoomListState,
    message: UIMessage,
    run: RoomRun,
    model: Model?,
    loading: Boolean,
    typingIn: Boolean,
    assistantFor: (UIMessage) -> Assistant?,
    content: @Composable () -> Unit,
) {
    val roomRoster = list.roster
    // Rooms: a long chime-in, hand-off or team step folds at about eight
    // lines ("Show all"), from its first word; the host's answer never folds,
    // nor does a lone dissent.
    val dissents = message.id in list.dissents
    val roomFold: @Composable () -> Unit = {
        me.rerere.rikkahub.ui.components.room.RoomReplyFold(
            enabled = me.rerere.rikkahub.ui.components.room.roomReplyFolds(message) && !dissents,
            key = message.id,
            maxHeight = list.foldHeight,
            live = loading || typingIn || message.finishedAt == null,
            content = content,
        )
    }
    // Rooms: a member's message sits beside the gutter that holds its face (a
    // group chat); the model is long-press info on the face or the name.
    val roomSpeaker = message
        .takeIf { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
        ?.let { roomRoster.peer(it.speakerId) }
    if (roomSpeaker != null) {
        val modelLine = remember(model) {
            model?.let {
                me.rerere.rikkahub.ui.components.room.ModelFamily.headerLine(
                    me.rerere.rikkahub.ui.components.message.tools.prettyModelName(it.displayName, it.modelId),
                    it.modelId,
                )
            }
        }
        me.rerere.rikkahub.ui.components.room.RoomRunRow(
            speaker = roomSpeaker,
            head = run == RoomRun.HEAD &&
                !message.parts.isEmptyUIMessage(),
            working = loading || typingIn,
            answering = me.rerere.rikkahub.ui.components.room.RoomThread.asker(message)
                ?.let { roomRoster.peer(it) },
            modelLine = modelLine,
            dissents = dissents,
            content = roomFold,
        )
    } else if (message.role == me.rerere.ai.core.MessageRole.ASSISTANT) {
        // Someone no longer in the room (taken out, or deleted): the same
        // gutter, empty, and its name at the top of its run.
        me.rerere.rikkahub.ui.components.room.RoomFormerRunRow(
            name = assistantFor(message)?.name?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.room_former_member),
            head = run == RoomRun.HEAD &&
                !message.parts.isEmptyUIMessage(),
            content = roomFold,
        )
    } else {
        roomFold()
    }
}

/**
 * Under a room message: a blind vote's tally (and the owner's pick) when the vote ended there, and
 * where the round left things when this is the row the standing goes under ([index] in the list).
 */
@Composable
internal fun RoomRowFooter(list: RoomListState, messageId: Uuid, index: Int, conversationId: String) {
    // M7e - the end of a room's blind vote: the tally, and the owner's pick.
    list.decideTallies[messageId.toString()]?.let { tally ->
        me.rerere.rikkahub.ui.components.room.DecideTallyCard(
            tally = tally,
            conversationId = conversationId,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    // Rooms: where the round left things ("Agreed · Disputed · Waiting on").
    val roomStanding = list.standing
    if (roomStanding != null && index == list.standingAt) {
        me.rerere.rikkahub.ui.components.room.RoomStandingStrip(
            agreed = roomStanding.agreed,
            disputed = roomStanding.disputed,
            open = roomStanding.open,
            roster = list.roster,
            modifier = Modifier.padding(top = 10.dp),
        )
    }
}

/**
 * An aside's line, one quiet centred line: who took it aside and what came of it. "open" goes back
 * into the aside, unless the aside was deleted since. Names come from [assistantById].
 */
@Composable
internal fun RoomAsideRow(
    line: UIMessage,
    assistantById: Map<Uuid, Assistant>,
    separator: String,
    modifier: Modifier = Modifier,
) {
    val actions = me.rerere.rikkahub.ui.components.room.LocalRoomActions.current
    // An aside deleted since keeps its line, without "open".
    val aside = me.rerere.rikkahub.room.RoomAside.asideOf(line)?.takeIf { it !in actions?.goneAsides.orEmpty() }
    val openAside = actions?.openAside
    me.rerere.rikkahub.ui.components.room.RoomAsideLine(
        together = me.rerere.rikkahub.room.RoomAside.names(
            me.rerere.rikkahub.room.RoomAside.membersOf(line).mapNotNull { assistantById[it]?.name },
            separator,
        ),
        result = me.rerere.rikkahub.room.RoomAside.resultOf(line),
        onOpen = if (aside != null && openAside != null) ({ openAside(aside) }) else null,
        modifier = modifier,
    )
}

/**
 * Right after the messages: the settled round's closing line ("Settled · Rex and Axon agree · 38s",
 * Sum up, Hear X out, Decide), then the asides' lines posted since it settled ([asideTail]).
 * [onRoomDecide] arms Decide with the round's question in the composer.
 */
internal fun LazyListScope.roomClosingItems(
    list: RoomListState?,
    conversation: Conversation,
    asideTail: List<AutoCompactionMessageGroup>,
    assistantById: Map<Uuid, Assistant>,
    asideSeparator: String,
    onRoomDecide: (String) -> Unit,
) {
    // Rooms: the round settled: "Settled · Rex and Axon agree · 38s", Sum up, Decide.
    val roomClosing = list?.closing
    if (list != null && roomClosing != null) {
        val roomRoster = list.roster
        item(key = "RoomClosing") {
            val actions = me.rerere.rikkahub.ui.components.room.LocalRoomActions.current
            val disagree = conversation.roomConfig.standing
                ?.takeIf { it.anchorId == roomClosing.anchorId.toString() }
                ?.disagrees == true
            me.rerere.rikkahub.ui.components.room.RoomClosingLine(
                summary = roomClosing,
                roster = roomRoster,
                // Hear X out only while X is still in the room.
                chips = roomClosing.chips(disagreement = disagree, members = roomRoster.members.map { it.id }).filter {
                    when (it) {
                        me.rerere.rikkahub.room.RoomClosingChip.SUM_UP -> actions?.sumUp != null
                        me.rerere.rikkahub.room.RoomClosingChip.HEAR_OUT -> actions?.hearOut != null
                        me.rerere.rikkahub.room.RoomClosingChip.DECIDE -> true
                    }
                },
                onChip = { chip ->
                    when (chip) {
                        me.rerere.rikkahub.room.RoomClosingChip.SUM_UP -> {
                            list.sumUpAsked = roomClosing.anchorId.toString()
                            actions?.sumUp?.invoke()
                        }
                        // A blind vote on the same question: Decide armed, the question in the composer; he sends it.
                        me.rerere.rikkahub.room.RoomClosingChip.DECIDE -> onRoomDecide(
                            me.rerere.rikkahub.room.RoomText.readdress(
                                draft = roomClosing.question,
                                members = roomRoster.members.map { it.id },
                                names = roomRoster.members.associate { it.id to it.name },
                                recipient = null,
                            ),
                        )
                        // "Hear X out": sent at once, as his own message.
                        me.rerere.rikkahub.room.RoomClosingChip.HEAR_OUT ->
                            roomClosing.dissenter?.let { actions?.hearOut?.invoke(it) }
                    }
                },
                modifier = Modifier
                    .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                    .padding(top = 12.dp),
                roundLine = list.roundLine,
            )
        }
    }
    // Rooms (C3): the asides' lines posted since the round settled, under its closing line.
    if (asideTail.isNotEmpty()) {
        items(items = asideTail, key = { it.id }) { group ->
            RoomAsideRow(
                line = group.displayMessage,
                assistantById = assistantById,
                separator = asideSeparator,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

/**
 * Near the end of the list in a room: the live tray ("Picking who answers…", and who is working
 * with nothing on screen yet), and the hand-off cap's Continue and Stop once the room asks.
 */
internal fun LazyListScope.roomLiveItems(
    roster: RoomRoster?,
    presence: RoomPresence,
    social: Boolean,
    onRoomContinue: (() -> Unit)?,
    onRoomStop: (() -> Unit)?,
) {
    // Rooms: "Picking who answers…", and who is working with nothing on screen yet.
    if (roster != null && presence.showsLiveTray()) {
        item("RoomLiveTray") {
            me.rerere.rikkahub.ui.components.room.RoomLiveTray(
                roster = roster,
                presence = presence,
                social = social,
                modifier = Modifier
                    .animateItem(fadeInSpec = tween(160), fadeOutSpec = tween(120), placementSpec = null)
                    .padding(top = 16.dp),
            )
        }
    }
    if (roster != null && presence.continueOffer && onRoomContinue != null) {
        item("RoomHopCap") {
            me.rerere.rikkahub.ui.components.room.RoomHopCapRow(
                onContinue = onRoomContinue,
                onStop = { onRoomStop?.invoke() },
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

/** The gap above a message that continues the same member's run. */
private val ROOM_CONTINUATION_GAP = 6.dp

/** The gap above a hand-off reply, where its connector line runs. */
private val HANDOFF_GAP = 20.dp
