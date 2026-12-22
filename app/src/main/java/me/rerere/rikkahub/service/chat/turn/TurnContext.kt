package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.TurnClock
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomTurnInputs
import me.rerere.rikkahub.service.TurnAttempt

/** One attempt's fixed facts, worked out once by [TurnResolver] before anything is written. Data only. */
internal class TurnContext(
    val conversationId: Uuid,
    val attempt: TurnAttempt,
    val settings: Settings,
    /** The whole user turn's deadline, and the clock its re-entries share. */
    val turnDeadline: Long,
    val clock: TurnClock,
    /** The chat as it stood when the attempt began. */
    val initialConversation: Conversation,
    /** Who answers, as this run may use it (its memory, recent chats and thinking level). */
    val assistant: Assistant,
    /** Someone other than the owner started this turn. */
    val othersTurn: Boolean,
    /** Rooms and crew tasks: what this wake must not write into, fixed at its first attempt. */
    val sealedForWake: Set<Uuid>?,
    /** Rooms and crew tasks: the messages present when this member's turn began. */
    val roomTurnStartIds: Set<Uuid>,
    /** Null outside a room (a crew task in a one-to-one chat is outside too). */
    val room: TurnRoom?,
    /** The turn's models in failover order; the attempt's failoverIndex walks it. */
    val effectiveFailoverChain: List<Uuid>,
    val model: Model,
    val senderName: String,
    val useExternalWebSearch: Boolean,
)

/** The room a turn is taken in. */
internal class TurnRoom(
    /** The member speaking; null when the room's own assistant answers, or it is the only member. */
    val roomSelfId: Uuid?,
    val roomMembers: List<Uuid>,
    val roomNames: Map<Uuid, String>,
    /** What the member's request is shaped from; its private recall is added once that has run. */
    val roomInputs: RoomTurnInputs,
)
