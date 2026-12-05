package me.rerere.rikkahub.service.chat

import kotlinx.coroutines.flow.StateFlow
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMemberTurn
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.service.ChatError
import kotlin.uuid.Uuid

/**
 * What the room controllers (round, parallel, split, minutes, team task) use from the chat
 * engine (Phase S.3). They used to hold all of ChatService; this is the whole of what they
 * touch, so a room change can't quietly reach into the rest of the engine, and a test can
 * stand in for it. Room-side state (presence, nudges, the other controllers) comes from
 * [ChatRoomOrchestrator] instead.
 */
internal interface RoomHost {
    val settingsStore: SettingsStore
    val providerManager: ProviderManager
    val errors: StateFlow<List<ChatError>>

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation>

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation)

    /** Writes the live state to the database after a field change; see ChatService.persistLiveState. */
    suspend fun persistLiveState(conversationId: Uuid)

    fun addError(error: Throwable, conversationId: Uuid? = null)

    /** One member's turn: the engine's ordinary turn, taken as [speakerAssistantId]. */
    suspend fun handleMessageComplete(
        conversationId: Uuid,
        speakerAssistantId: Uuid,
        turnDeadlineMs: Long?,
        roomWake: RoomWake? = null,
        roomTurn: RoomMemberTurn? = null,
    )

    /** The owner sent a message that is still waiting in the queue. */
    fun ownerMessageQueued(conversationId: Uuid): Boolean

    /** His name for the rooms' prompts (nickname, else his user profile's); "" when none is known. */
    suspend fun roomOwnerName(): String
}
