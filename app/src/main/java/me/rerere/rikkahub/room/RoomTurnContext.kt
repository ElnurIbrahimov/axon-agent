package me.rerere.rikkahub.room

import me.rerere.ai.ui.ReplyOwner
import me.rerere.rikkahub.data.ai.RoomProjectionSpec
import me.rerere.rikkahub.data.ai.RoomPromptContext
import kotlin.uuid.Uuid

/** Per-wake details beyond the reason: how readily the member speaks, what it was asked. */
data class RoomCueExtras(
    val voice: RoomVoice = RoomVoice.NORMAL,
    val request: String? = null,
    val hopsLeft: Int = 0,
    val noHandBack: Boolean = false,
    val note: String? = null,
    /** Team-task turns: the whole cue. */
    val task: String? = null,
)

/** Everything a room member's turn is shaped from; pure, so tests build exactly what production does. */
data class RoomTurnInputs(
    val conversationId: Uuid,
    /** The member speaking; null for a 1:1 turn. */
    val speaker: Uuid?,
    /** Why it speaks; null for a resume after an approval (no new cue). */
    val wake: RoomWake?,
    val hostId: Uuid,
    /** The roster, host first. */
    val members: List<Uuid>,
    val mode: RoomMode,
    val names: Map<Uuid, String>,
    /** Member id -> one-line role. */
    val roles: Map<Uuid, String> = emptyMap(),
    val ownerName: String,
    /**
     * The live board, rendered by [RoomTaskBoard.renderForCue]. Non-blank also brings the board
     * rules into the stable rules, so a resume (no wake) passes it too.
     */
    val board: String = "",
    /** The claims list, rendered by [RoomClaims.renderForCue] (decisions included). */
    val claims: String = "",
    /** A claim is still open ([RoomClaims.open]): that also brings the board rules. */
    val openClaims: Boolean = false,
    /** A team task is running in this room: the board rules ride the stable rules until it ends. */
    val teamTask: Boolean = false,
    /**
     * Messages that existed when this wake started. A fresh wake writes a NEW message even when
     * its own earlier reply is last; a resume passes none and continues its parked reply.
     */
    val sealed: Set<Uuid> = emptySet(),
    /** The room runs everyone at once: reactions and raised hands exist in its rules. */
    val wave: Boolean = false,
    val extras: RoomCueExtras = RoomCueExtras(),
    /** The room's purpose from its settings. */
    val purpose: String = "",
    /** Where the room stood after its last round, as the cue shows it; blank = none. */
    val standing: String = "",
    /** Member id -> voice card (`Assistant.roomVoice`); the speaker's closes its turn. */
    val voiceCards: Map<Uuid, String> = emptyMap(),
    /** What the speaker knows about the owner that the others don't ([RoomPrivateRecall.lines]). */
    val privateKnowledge: List<String> = emptyList(),
    /** A chat room ([RoomKind.SOCIAL]): the group-chat rules and cues. */
    val social: Boolean = false,
    /** Bound to someone else's Telegram chat (isOthersTurn): the rules say who those people are. */
    val bridged: Boolean = false,
    /** Who wrote the message this round answers, when not him ([RoomProjection.bridgedWriter]). */
    val writerName: String? = null,
    /** Left out of the wire view ([RoomProjectionSpec.hidden]); set only in someone else's turn. */
    val hidden: Set<Uuid> = emptySet(),
)

/**
 * Turns that answer no new message of anyone's: his "Let in" on a raised hand, and the app's own
 * (a worker's result, board work). A reply, a whisper or a standup answers the newest message, and
 * that message only has a sender when someone else wrote it, so those keep the writer.
 */
private val NOT_FROM_THE_NEWEST_MESSAGE = setOf(WakeReason.RAISED_HAND, WakeReason.CONTINUED)

/**
 * The room part of a member's request, or null for a 1:1 turn (whose request must not change).
 */
fun buildRoomPromptContext(inputs: RoomTurnInputs): RoomPromptContext? {
    val self = inputs.speaker ?: return null
    if (inputs.members.size < 2) return null
    val owner = RoomOwnerName.label(inputs.ownerName)
    val roster = inputs.members.map { id ->
        RoomMemberCard(
            id = id,
            name = inputs.names[id].orEmpty(),
            role = inputs.roles[id].orEmpty(),
            isLead = id == inputs.hostId,
        )
    }
    val leadName = inputs.names[inputs.hostId]?.ifBlank { null } ?: "the lead"
    val cue = inputs.wake?.let { wake ->
        RoomPreamble.cue(
            RoomCue(
                reason = wake.reason,
                ownerName = owner,
                leadName = leadName,
                addressedByName = wake.addressedBy?.let { inputs.names[it] },
                board = inputs.board,
                claims = inputs.claims,
                leadMayInvite = !inputs.wave && inputs.mode == RoomMode.HOST_INVITES && self == inputs.hostId,
                voice = inputs.extras.voice,
                request = inputs.extras.request,
                hopsLeft = inputs.extras.hopsLeft,
                noHandBack = inputs.extras.noHandBack,
                note = inputs.extras.note,
                task = inputs.extras.task,
                standing = inputs.standing,
                selfName = inputs.names[self].orEmpty(),
                role = inputs.roles[self].orEmpty(),
                voiceCard = inputs.voiceCards[self].orEmpty(),
                privateKnowledge = inputs.privateKnowledge,
                othersDue = wake.othersDue,
                passedAlone = wake.passedAlone,
                social = inputs.social,
                greeting = inputs.social && wake.greeting,
                // Only a round answering the newest message may be someone else's: his Let in and
                // the app's own turns add no message of theirs.
                writerName = inputs.writerName?.takeIf { wake.reason !in NOT_FROM_THE_NEWEST_MESSAGE },
            )
        )
    }
    val selfName = inputs.names[self].orEmpty()
    return RoomPromptContext(
        preamble = RoomPreamble.build(
            self = self,
            roster = roster,
            ownerName = owner,
            mode = inputs.mode,
            wave = inputs.wave,
            purpose = inputs.purpose,
            liveTask = inputs.teamTask,
            liveBoard = inputs.board.isNotBlank() || inputs.openClaims,
            social = inputs.social,
            bridged = inputs.bridged,
        ),
        cue = cue,
        projection = RoomProjectionSpec(
            selfId = self,
            hostId = inputs.hostId,
            names = inputs.names,
            ownerName = owner,
            hidden = inputs.hidden,
        ),
        replyOwner = ReplyOwner(
            speakerId = self,
            untaggedIsMine = self == inputs.hostId,
            sealed = inputs.sealed,
        ),
        speakerCut = selfName.takeIf { it.isNotBlank() }?.let {
            RoomSpeakerCutSpec(
                self = it,
                others = inputs.members.filter { id -> id != self }.mapNotNull { id -> inputs.names[id] },
                owner = owner,
                cutColleagueLabels = inputs.wake?.reason != WakeReason.PANEL_SYNTHESIS,
            )
        },
        cacheSessionId = "${inputs.conversationId}/$self",
    )
}
