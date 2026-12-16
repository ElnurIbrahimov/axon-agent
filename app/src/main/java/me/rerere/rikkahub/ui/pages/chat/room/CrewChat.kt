package me.rerere.rikkahub.ui.pages.chat.room

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.subagent.CrewSeats
import kotlin.uuid.Uuid

/**
 * Crew (B7) - a 1:1 chat with a lead, and the crew chat it can become ("Bring the crew in").
 * Pure, so the chat page and its tests read the same rules.
 */
internal object CrewChat {

    /**
     * The crew a 1:1 chat with [lead] works with: the lead, then the crew members of its seats
     * that can work. Empty in a crew chat, or when the lead has no crew member who can work.
     */
    fun oneToOneRoster(conversation: Conversation, lead: Assistant?, assistants: List<Assistant>): List<Uuid> {
        if (conversation.roomMode.isRoom || lead == null) return emptyList()
        val roster = CrewSeats.roster(lead, assistants)
        return if (roster.size > 1) roster else emptyList()
    }

    /**
     * A 1:1 chat's crew as its composer shows it: who the crew-task card shows ([cardIds]), whether
     * the "Crew task" chip is offered ([canWork]), and whether a crew task is still open there with
     * its crew gone ([gone]): the next message ends that task with a notice, so the card shows the
     * lead alone, says the crew is gone and offers End, never a Carry on that would do nothing.
     */
    data class OneToOneCrew(val cardIds: List<Uuid>, val canWork: Boolean, val gone: Boolean)

    fun oneToOne(conversation: Conversation, lead: Assistant?, assistants: List<Assistant>): OneToOneCrew {
        val crew = oneToOneRoster(conversation, lead, assistants)
        return when {
            crew.isNotEmpty() -> OneToOneCrew(crew, canWork = true, gone = false)
            !conversation.roomMode.isRoom && conversation.roomConfig.teamTask?.active == true ->
                OneToOneCrew(listOf(conversation.assistantId), canWork = false, gone = true)
            else -> OneToOneCrew(emptyList(), canWork = false, gone = false)
        }
    }

    /** "Bring the crew in" shows in a 1:1 chat whose assistant has a crew member who can work. */
    fun canBringIn(conversation: Conversation, lead: Assistant?, assistants: List<Assistant>): Boolean =
        oneToOneRoster(conversation, lead, assistants).isNotEmpty()

    /**
     * [conversation] made a crew chat led by [lead]: the room's members so far that still exist (a
     * room he ended keeps them), then each working seat's crew member in roster order, up to
     * [RoomScheduler.MAX_MEMBERS] with the lead. A chat that was not a room answers on mention, as
     * a room made by adding a second agent does. It comes in talk-only unless he picked work mode
     * or a crew task is running there (a finished 1:1 task would otherwise read as work mode).
     * Unchanged when no crew member can join.
     */
    fun bringIn(conversation: Conversation, lead: Assistant, assistants: List<Assistant>): Conversation {
        if (conversation.roomMode.isRoom) return conversation
        val known = assistants.mapTo(HashSet()) { it.id }
        val crew = CrewSeats.working(lead, assistants).mapNotNull { it.linkedAssistantId }
        val joined = (RoomScheduler.members(lead.id, conversation.participants).filter { it in known } + crew)
            .distinct()
            .take(RoomScheduler.MAX_MEMBERS)
        if (joined.size < RoomScheduler.MIN_MEMBERS) return conversation
        val config = conversation.roomConfig
        return conversation.copy(
            participants = joined,
            roomHostId = lead.id,
            roomMode = RoomMode.MENTION,
            roomConfig = if (config.kind == null && config.teamTask?.active != true) config.copy(kind = RoomKind.SOCIAL) else config,
        )
    }
}
