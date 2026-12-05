package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.room.RoomDaily
import me.rerere.rikkahub.room.RoomMinutes
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomTaskStore
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import java.time.LocalDate
import kotlin.uuid.Uuid

/**
 * Today's minutes of a room for the Today page: one fast-model call a little after the room
 * goes quiet (a newer round replaces a pending one), over today's public messages and the
 * open board. Whispers are never in it.
 */
internal class ChatRoomMinutes(private val engine: RoomHost) {

    suspend fun write(conversationId: Uuid) {
        try {
            val conversation = engine.getConversationFlow(conversationId).value
            if (!conversation.roomMode.isRoom) return
            val host = conversation.roomHostId ?: conversation.assistantId
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
            val names = settings.assistants.associate { it.id to it.name }
            val owner = me.rerere.rikkahub.room.RoomOwnerName.label(engine.roomOwnerName())
            val today = LocalDate.now().toString()
            val zone = TimeZone.currentSystemDefault()
            val messages = conversation.currentMessages.filter { message ->
                message.createdAt.date.toString() == today &&
                    RoomProjection.whisperFor(message, host) == null &&
                    !RoomPass.isDropped(message) &&
                    message.toText().isNotBlank() &&
                    (message.role == MessageRole.ASSISTANT || RoomProjection.isOwnerTurn(message))
            }.takeLast(TRANSCRIPT_MESSAGES)
            if (messages.none { it.role == MessageRole.ASSISTANT }) return
            val transcript = messages.joinToString("\n") { message ->
                val who = if (message.role == MessageRole.USER) owner else names[message.speakerId ?: host] ?: "Agent"
                "$who: " + message.toText().replace('\n', ' ').take(MESSAGE_MAX)
            }.takeLast(RoomDaily.TRANSCRIPT_MAX)
            val open = try {
                org.koin.java.KoinJavaComponent.getKoin().get<RoomTaskStore>().read(conversationId.toString())
                    .filter { it.status != RoomTaskEntity.Status.DONE.wire && it.status != RoomTaskEntity.Status.DROPPED.wire }
                    .take(OPEN_ITEMS)
                    .map { row -> "- " + row.title + (row.ownerMember?.let { id -> names.entries.firstOrNull { it.key.toString() == id }?.value }?.let { " ($it)" } ?: "") }
            } catch (missing: Exception) {
                Log.w(TAG, "board unavailable for minutes", missing)
                emptyList()
            }
            val model = settings.findModelById(settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val handler = engine.providerManager.getProviderByType(provider)
            val text = withTimeoutOrNull(TIMEOUT_MS) {
                handler.generateBackgroundText(
                    source = "room_minutes",
                    conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(UIMessage.user(RoomDaily.minutesPrompt(owner, transcript, open))),
                    params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel).copy(maxTokens = MAX_TOKENS),
                ).message.toText().trim()
            }?.takeIf { it.isNotBlank() } ?: return
            engine.updateConversationState(conversationId) { current ->
                current.copy(
                    roomConfig = current.roomConfig.copy(
                        minutes = RoomMinutes(day = today, text = text.take(RoomDaily.MINUTES_MAX), atMs = System.currentTimeMillis()),
                    ),
                )
            }
            engine.persistLiveState(conversationId)
            Log.i(TAG, "room minutes written (${text.length} chars, zone=$zone)")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Advisory: no minutes today is the same as no news.
            Log.w(TAG, "room minutes failed", failure)
        }
    }

    private companion object {
        const val TAG = "ChatRoomMinutes"
        const val TIMEOUT_MS = 20_000L
        const val MAX_TOKENS = 400
        const val TRANSCRIPT_MESSAGES = 60
        const val MESSAGE_MAX = 400
        const val OPEN_ITEMS = 8
    }
}
