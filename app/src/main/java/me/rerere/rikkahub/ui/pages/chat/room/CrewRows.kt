package me.rerere.rikkahub.ui.pages.chat.room

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.toArgb
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.ui.components.room.RoomMemoryChip
import me.rerere.rikkahub.ui.components.room.RoomMindChangeMark
import me.rerere.rikkahub.ui.components.room.RoomReplyStub
import me.rerere.rikkahub.ui.components.room.RoomRoster
import me.rerere.rikkahub.ui.components.room.RoomWhisperStub
import me.rerere.rikkahub.ui.components.room.SplitDecisionCard
import me.rerere.rikkahub.ui.components.room.TeamProposalButton
import me.rerere.rikkahub.ui.components.room.roomPrivateRecallOf
import kotlin.uuid.Uuid

/*
 * What a message draws only in a crew chat. ChatMessage reads it once ([LocalCrewRowLayer]); a 1:1
 * chat reads null and draws none of it.
 */

/**
 * A crew chat's rows around one message. That there is one at all is the header rule: the run row
 * beside the gutter names the speaker, so the message draws no header of its own (and its reply
 * versions do not swipe). A pass or failure chip and a crew task's proof row are not here: a 1:1
 * chat draws them too (an old transcript's pass, a 1:1 crew task's answer).
 */
@Stable
internal interface CrewRowLayer {
    /** Above the message: the member his message answers, and who alone sees a whisper. */
    @Composable
    fun ReplyStubs(message: UIMessage)

    /** Under a member's reply, before the reactions: "Vera changed their mind · was: …". */
    @Composable
    fun MindChange(message: UIMessage)

    /** Under a member's reply that drew on what only its speaker remembers; [onOpen] shows which. */
    @Composable
    fun RecallLine(message: UIMessage, onOpen: (() -> Unit)?)

    /** Under the round's last answer when the members back different options. */
    @Composable
    fun SplitCard(message: UIMessage)

    /** Under a member's reply that proposes a crew task: the button that runs it. */
    @Composable
    fun Proposal(message: UIMessage)

    /**
     * A member's text as it is drawn: its own leaked "[Name]:" label ([speakerName]) gone, and each
     * member it mentions (@Name) in that member's colour.
     */
    fun speakerText(text: String, speakerName: String): String
}

/** A crew chat's rows, over its [roster] (who is in it, lead first, and their colours). */
@Immutable
internal data class RosterCrewRows(val roster: RoomRoster) : CrewRowLayer {
    @Composable
    override fun ReplyStubs(message: UIMessage) {
        // The owner's message says which member it answered.
        val repliedPeer = message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>()
            .firstOrNull { it.reason == RoomProjection.REPLY_REASON && message.role == MessageRole.USER }
            ?.addressedBy
            ?.let { raw ->
                try {
                    Uuid.parse(raw)
                } catch (notAnId: IllegalArgumentException) {
                    null
                }
            }
            ?.let { roster.peer(it) }
        if (repliedPeer != null) RoomReplyStub(repliedPeer)
        // A whisper, or the answer to one, says who alone sees it.
        RoomProjection.whisperFor(message, roster.hostId)?.let { roster.peer(it) }?.let { RoomWhisperStub(it) }
    }

    @Composable
    override fun MindChange(message: UIMessage) {
        if (message.role == MessageRole.ASSISTANT) RoomMindChangeMark(messageId = message.id)
    }

    @Composable
    override fun RecallLine(message: UIMessage, onOpen: (() -> Unit)?) {
        if (message.role == MessageRole.ASSISTANT) {
            val privateRecall = remember(message.id, message.annotations) { roomPrivateRecallOf(message) }
            val recallPeer = roster.peer(message.speakerId)
            if (privateRecall > 0 && recallPeer != null) {
                RoomMemoryChip(peer = recallPeer, count = privateRecall, onClick = onOpen)
            }
        }
    }

    @Composable
    override fun SplitCard(message: UIMessage) {
        message.annotations.filterIsInstance<UIMessageAnnotation.RoomSplit>().firstOrNull()?.let { split ->
            SplitDecisionCard(message, split, roster)
        }
    }

    @Composable
    override fun Proposal(message: UIMessage) {
        if (message.role == MessageRole.ASSISTANT) {
            val proposal = remember(message.parts) { RoomTaskFlow.proposalIn(message.toText()) }
            proposal?.let { TeamProposalButton(goal = it) }
        }
    }

    override fun speakerText(text: String, speakerName: String): String = RoomText.linkifyMentions(
        text = RoomText.stripSpeakerPrefix(text, speakerName),
        members = roster.members.map { it.id },
        names = roster.members.associate { it.id to it.name },
        inkArgb = { id -> roster.peer(id)?.ink?.ink?.toArgb() },
    )
}

/** The rows of a chat with [roster]: null for a 1:1 chat, which has none. */
internal fun crewRowsOf(roster: RoomRoster?): CrewRowLayer? = roster?.let(::RosterCrewRows)

/** Provided wherever [me.rerere.rikkahub.ui.components.room.LocalRoomRoster] is; null in a 1:1 chat. */
internal val LocalCrewRowLayer = staticCompositionLocalOf<CrewRowLayer?> { null }
