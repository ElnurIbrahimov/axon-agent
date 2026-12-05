package me.rerere.rikkahub.ui.components.room

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.room.RoomText
import me.rerere.rikkahub.subagent.TeammateFaceSource
import me.rerere.rikkahub.ui.theme.AgentColors
import me.rerere.rikkahub.ui.theme.AgentInk
import kotlin.uuid.Uuid

/** One room member as the chat draws it. */
@Immutable
data class RoomPeer(
    val id: Uuid,
    val name: String,
    val avatar: Avatar,
    val ink: AgentInk,
    /** Its face: its picture, else its sculpture (see [assistantFaceSource]). */
    val face: TeammateFaceSource = assistantFaceSource(name, avatar, look = null),
    /** What it is good at, in one line: its role; blank when it has none (nothing shows then). */
    val role: String = "",
)

/** The room's members, host first, with their colours. Null outside a room. */
@Immutable
data class RoomRoster(
    val hostId: Uuid,
    val members: List<RoomPeer>,
) {
    private val byId = members.associateBy { it.id }

    fun peer(id: Uuid?): RoomPeer? = byId[id ?: hostId]

    companion object {
        /** [defaultName]: what a member with a blank name is called ([RoomText.memberName]). */
        fun of(hostId: Uuid, members: List<Uuid>, assistants: List<Assistant>, dark: Boolean, defaultName: String): RoomRoster {
            val known = assistants.associateBy { it.id }
            val kilns = AgentColors.assign(members.map { it to known[it]?.accent })
            return RoomRoster(
                hostId = hostId,
                members = members.mapNotNull { id ->
                    val assistant = known[id] ?: return@mapNotNull null
                    RoomPeer(
                        id = id,
                        name = RoomText.memberName(assistant.name, defaultName),
                        avatar = assistant.avatar,
                        ink = AgentColors.ink(kilns.getValue(id), dark),
                        face = assistantFaceSource(assistant.name, assistant.avatar, assistant.look),
                        role = assistant.roomRole.trim(),
                    )
                },
            )
        }
    }
}

/** Provided around the chat list in a room; null in a 1:1 chat. */
val LocalRoomRoster = staticCompositionLocalOf<RoomRoster?> { null }
