package me.rerere.rikkahub.web.dto

import java.time.LocalDate
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomScheduler
import me.rerere.rikkahub.room.RoomTaskFlow
import me.rerere.rikkahub.room.TeamTaskState
import me.rerere.rikkahub.ui.components.ai.completion.RoomMentionPalette
import me.rerere.rikkahub.ui.pages.chat.room.CrewChat

/*
 * B8c W7/W8: a chat's crew as the web companion reads it. A crew member is a hidden assistant: the
 * browser gets its name and face, never its prompt, model, tools or memory.
 */

/** One crew member as a message header or the crew-task card draws it. */
@Serializable
data class CrewMemberDto(
    val id: String,
    /** Blank when its assistant was deleted ([gone]). */
    val name: String,
    /** The face: an emoji, or an image the browser loads through the files route. */
    val emoji: String? = null,
    val imageUrl: String? = null,
    /** "Role in a crew": what it is good at, in one line. */
    val role: String = "",
    /** Leads the crew: a crew chat's lead, or a 1:1 chat's own assistant. */
    val lead: Boolean = false,
    /** Its assistant was deleted (the phone says "Former member"). */
    val gone: Boolean = false,
)

/** A name the `@` palette offers (the phone's one palette, RoomMentionPalette). */
@Serializable
data class CrewMentionDto(
    /** The crew member's assistant id. */
    val id: String,
    val name: String,
    /** A 1:1 chat: what the crew member is good at. */
    val detail: String? = null,
)

/** One item of a crew task: its board row's title and status, who does it and how. */
@Serializable
data class CrewTaskItemDto(
    val id: String,
    val title: String,
    /** open, claimed, blocked, done or dropped. */
    val status: String,
    /** The crew member who does it. */
    val assignee: String? = null,
    /** "read" (looks things up) or "act" (touches the phone or the outside world). */
    val kind: String,
    /** The crew helper run working it in the background, if one does. */
    val runId: String? = null,
)

/** The crew task the phone's card shows (only while it runs or waits on him). */
@Serializable
data class CrewTaskDto(
    val id: String,
    val goal: String,
    /** planning, running, check, review, final or ask_owner. */
    val phase: String,
    /** The lead's member id. */
    val lead: String,
    /** What the crew asks him (phase ask_owner); null = paused by his own message. */
    val question: String? = null,
    val turnsUsed: Int,
    val turnCap: Int,
    /** The plan's items, in plan order. */
    val items: List<CrewTaskItemDto> = emptyList(),
)

/**
 * A crew chat, or a 1:1 chat with a lead whose crew can work: who is in it (lead first), who `@`
 * names, and a summary of the chat's crew settings (room_config).
 */
@Serializable
data class CrewDto(
    val members: List<CrewMemberDto>,
    val mentions: List<CrewMentionDto>,
    /** `@everyone` is offered: a crew chat (a 1:1 chat has no everyone). */
    val everyone: Boolean,
    /** "social" (talk-only) or "work". */
    val kind: String,
    /** Today's limit in USD; null = none (a 1:1 chat has no crew limit). */
    val capUsd: Double? = null,
    val spentUsd: Double = 0.0,
    /** Today's limit is used up: only the lead answers. */
    val overBudget: Boolean = false,
    /** The crew task, while it runs or waits on him. */
    val task: CrewTaskDto? = null,
    /** A 1:1 crew task whose crew is gone: his next message ends it. */
    val crewGone: Boolean = false,
    /**
     * A crew chat: faces of those who spoke here and are no longer members (removed from the chat,
     * or deleted: [CrewMemberDto.gone]), so their old messages keep a name, as on the phone.
     */
    val speakers: List<CrewMemberDto> = emptyList(),
)

/**
 * The crew of [conversation], or null for a chat with none. A crew chat: its members, `@` over them
 * and `@everyone`, its limit and today's spend. A 1:1 chat with a lead: the crew the phone's card
 * shows (CrewChat.oneToOne) and `@` over the lead's working seats. [board] is the chat's board (the
 * task items' titles and status); [today] is the local day spend is kept for.
 */
fun webCrew(
    conversation: Conversation,
    settings: Settings,
    board: List<RoomTaskEntity> = emptyList(),
    today: String = LocalDate.now().toString(),
): CrewDto? {
    val byId = settings.assistants.associateBy { it.id }
    val config = conversation.roomConfig
    val task = config.teamTask?.takeIf { it.active }?.toDto(board)
    if (conversation.roomMode.isRoom) {
        val host = conversation.roomHostId ?: conversation.assistantId
        val roster = RoomScheduler.members(host, conversation.participants)
        val members = roster.map { id -> crewMember(id, byId[id], lead = id == host) }
        val formerSpeakers = conversation.messageNodes.asSequence()
            .flatMap { node -> node.messages.asSequence() }
            .mapNotNull { it.speakerId }
            .filter { it !in roster }
            .distinct()
            .map { id -> crewMember(id, byId[id], lead = false) }
            .toList()
        return CrewDto(
            members = members,
            mentions = members.filter { !it.gone && it.name.isNotBlank() && '@' !in it.name }.map { CrewMentionDto(it.id, it.name.trim()) },
            everyone = true,
            kind = config.kindOf().name.lowercase(),
            capUsd = config.capUsd,
            spentUsd = config.spentToday(today).usd,
            overBudget = config.overBudget(today),
            task = task,
            speakers = formerSpeakers,
        )
    }
    val lead = byId[conversation.assistantId]
    val crew = CrewChat.oneToOne(conversation, lead, settings.assistants)
    // The phone's 1:1 palette: the lead's seats he left on (ChatPage passes assistant.subAgents).
    val mentions = RoomMentionPalette.candidatesOf(lead?.subAgents.orEmpty())
        .map { CrewMentionDto(it.id.toString(), it.name, it.detail) }
    if (crew.cardIds.isEmpty() && mentions.isEmpty()) return null
    return CrewDto(
        members = crew.cardIds.map { id -> crewMember(id, byId[id], lead = id == conversation.assistantId) },
        mentions = mentions,
        everyone = false,
        kind = config.kindOf().name.lowercase(),
        task = task,
        crewGone = crew.gone,
    )
}

private fun crewMember(id: Uuid, assistant: Assistant?, lead: Boolean): CrewMemberDto {
    if (assistant == null) return CrewMemberDto(id = id.toString(), name = "", lead = lead, gone = true)
    val avatar = assistant.avatar
    return CrewMemberDto(
        id = id.toString(),
        name = assistant.name,
        emoji = (avatar as? Avatar.Emoji)?.content,
        imageUrl = (avatar as? Avatar.Image)?.url,
        role = assistant.roomRole,
        lead = lead,
    )
}

private fun TeamTaskState.toDto(board: List<RoomTaskEntity>) = CrewTaskDto(
    id = id,
    goal = goal,
    phase = phase.name.lowercase(),
    lead = lead,
    question = question,
    turnsUsed = turnsUsed,
    turnCap = turnCap,
    items = RoomTaskFlow.rows(this, board).map { row ->
        val item = items[row.id]
        CrewTaskItemDto(
            id = row.id,
            title = row.title,
            status = row.status,
            assignee = item?.assignee ?: row.ownerMember,
            kind = item?.kind ?: me.rerere.rikkahub.room.TeamItem.KIND_ACT,
            runId = row.runId ?: item?.runId,
        )
    },
)

/**
 * A split card's answer from the browser: [decided] is the member whose option he goes with, or
 * "settle" (let them settle it), as the phone's card writes it.
 */
@Serializable
data class RoomSplitDecisionRequest(
    val messageId: String,
    val decided: String,
)

/** The events stream's `crew_list_invalidate`: the crew chats listed across assistants changed. */
@Serializable
data class CrewListInvalidateEvent(
    val type: String = "crew_list_invalidate",
    val timestamp: Long,
)
