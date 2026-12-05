package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomQuickLimits
import me.rerere.rikkahub.room.roomQuickModel
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import kotlin.uuid.Uuid

/**
 * C2 - what changed a member's mind: one fast call the first time its sheet opens, read strictly
 * ([RoomMindChange.parseExplanation]) and kept on the reply, so it is never asked again. A call
 * that finds nothing keeps nothing: the next open may ask once more.
 */
internal class ChatRoomMindChange(private val engine: RoomHost) {

    /** What moved the change marked on [messageId]: kept, else asked now; null when it cannot be told. */
    suspend fun explain(conversationId: Uuid, messageId: Uuid): RoomMindChange.Explanation? {
        val conversation = engine.getConversationFlow(conversationId).value
        val messages = conversation.currentMessages
        val carrier = messages.firstOrNull { it.id == messageId } ?: return null
        RoomMindChange.explanationOf(carrier)?.let { return it }
        val host = conversation.roomHostId ?: conversation.assistantId
        val mark = RoomMindChange.marks(messages, host)[messageId] ?: return null
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        val names = settings.assistants.associate { it.id to it.name }
        val context = RoomMindChange.context(messages, host, mark, names) ?: return null
        // The member's own model when there is no fast model: the one its reply was written with.
        val ownModel = listOfNotNull(mark.newId, mark.firstId)
            .firstNotNullOfOrNull { id -> messages.firstOrNull { it.id == id }?.modelId }
            ?: conversation.roomConfig.modelOf(mark.member)
            ?: settings.getAssistantById(mark.member)?.chatModelId
            ?: settings.chatModelId
        val quick = roomQuickModel(settings, ownModel, LIMITS) ?: return null
        val raw = try {
            withTimeoutOrNull(quick.timeoutMs) {
                engine.providerManager.getProviderByType(quick.provider).generateBackgroundText(
                    source = "room_mind_change",
                    conversationId = conversationId.toString(),
                    providerSetting = quick.provider,
                    messages = listOf(UIMessage.user(RoomMindChange.prompt(context))),
                    params = backgroundTextGenerationParams(quick.model, quick.reasoning).copy(maxTokens = quick.maxTokens),
                ).message.toText()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "room mind change: the call failed", failure)
            null
        } ?: return null
        val found = RoomMindChange.parseExplanation(raw, context.colleagues) ?: return null
        engine.updateConversationState(conversationId) { current ->
            current.updateRoomMessage(messageId) { RoomMindChange.explained(it, found) }
        }
        engine.persistLiveState(conversationId)
        return found
    }

    private companion object {
        const val TAG = "ChatRoomMindChange"

        /** Two short lines, like the read after the lead's answer; an own model that thinks gets room for it. */
        val LIMITS = RoomQuickLimits(
            fastTimeoutMs = 8_000L,
            ownTimeoutMs = 15_000L,
            tokens = 240,
            thinkingTimeoutMs = 25_000L,
            thinkingTokens = 3_000,
        )
    }
}
