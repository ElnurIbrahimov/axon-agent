package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/**
 * The "+" sheet's Model and Thinking in a room, where they apply to everyone, and the room's send
 * gate. A member thinks with its room model ([RoomConfig.models]), else its own, else the app's
 * default: the order the engine uses (ChatRoomOrchestrator, ChatService).
 */
object RoomModels {

    /** What the Model row shows in a room. */
    sealed interface Pick {
        /** Every member thinks with [model]. */
        data class One(val model: Model) : Pick

        /** The members think with different models. */
        data object Mixed : Pick

        /** No member has a model that exists. */
        data object None : Pick
    }

    /** The room's Model and Thinking rows. [reasoning] null = each agent keeps its own. */
    data class Summary(val model: Pick, val canReason: Boolean, val reasoning: ReasoningLevel?)

    /** The model id [member] thinks with in this room; null when it has none or is gone. */
    fun resolve(config: RoomConfig, member: Uuid, settings: Settings): Uuid? {
        val assistant = settings.getAssistantById(member) ?: return null
        return config.modelOf(member) ?: assistant.chatModelId ?: settings.chatModelId
    }

    private fun modelOf(config: RoomConfig, member: Uuid, settings: Settings): Model? =
        resolve(config, member, settings)?.let { settings.findModelById(it) }

    /** Whether at least one member resolves to a model that exists in the providers. */
    fun canSend(config: RoomConfig, members: List<Uuid>, settings: Settings): Boolean =
        members.any { modelOf(config, it, settings) != null }

    /**
     * The send gate for [conversation]: null outside a room of two or more (there the chat's own
     * model decides, as before), else whether at least one member has a model that exists.
     */
    fun sendGate(conversation: Conversation, settings: Settings): Boolean? {
        val members = membersOf(conversation) ?: return null
        return canSend(conversation.roomConfig, members, settings)
    }

    /** [modelId] as the room model of every one of [members]; other entries stay. */
    fun forEveryone(config: RoomConfig, members: List<Uuid>, modelId: Uuid): RoomConfig =
        config.copy(models = config.models + members.associate { it.toString() to modelId.toString() })

    /** The room model all of [members] have, or null when one has none or they differ. */
    fun shared(config: RoomConfig, members: List<Uuid>): String? =
        members.map { config.models[it.toString()] }.distinct().singleOrNull()

    /** [member] joins [existing]: when they all share one room model, it gets that model too. */
    fun joining(config: RoomConfig, existing: List<Uuid>, member: Uuid): RoomConfig {
        val model = shared(config, existing) ?: return config
        return config.copy(models = config.models + (member.toString() to model))
    }

    /** What the Model row shows: the one model every member resolves to, else Mixed (or None). */
    fun pick(config: RoomConfig, members: List<Uuid>, settings: Settings): Pick {
        val ids = members
            .filter { settings.getAssistantById(it) != null }
            .map { resolve(config, it, settings) }
            .distinct()
        if (ids.size > 1) return Pick.Mixed
        val model = ids.singleOrNull()?.let { settings.findModelById(it) } ?: return Pick.None
        return Pick.One(model)
    }

    fun summary(config: RoomConfig, members: List<Uuid>, settings: Settings): Summary = Summary(
        model = pick(config, members, settings),
        canReason = members.any { modelOf(config, it, settings)?.abilities?.contains(ModelAbility.REASONING) == true },
        reasoning = config.reasoningLevel,
    )

    /**
     * How hard [speaker] thinks on its turn: the room's level when one is set and this is a room
     * member's turn (a room of two or more, as the engine counts it), else [own].
     */
    fun reasoningFor(conversation: Conversation, speaker: Uuid?, own: ReasoningLevel): ReasoningLevel {
        if (speaker == null || membersOf(conversation) == null) return own
        return conversation.roomConfig.reasoningLevel ?: own
    }

    /** The roster of a room of two or more; null for a chat that is not one. */
    private fun membersOf(conversation: Conversation): List<Uuid>? {
        if (!conversation.roomMode.isRoom) return null
        val members = RoomScheduler.members(conversation.roomHostId ?: conversation.assistantId, conversation.participants)
        return members.takeIf { it.size >= RoomScheduler.MIN_MEMBERS }
    }
}
