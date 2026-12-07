package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.room.MemberTurnResult
import me.rerere.rikkahub.room.RoomQuickLimits
import me.rerere.rikkahub.room.RoomStanding
import me.rerere.rikkahub.room.TurnOutcome
import me.rerere.rikkahub.room.roomQuickModel
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import kotlin.uuid.Uuid

/**
 * After a round where two or more members spoke: one short call (the fast model, else the host's) writes where the room
 * stands ([RoomStanding]) and keeps it on the room, for every member's next turn.
 */
internal class ChatRoomStanding(private val engine: RoomHost) {

    /** Worth a call: two or more members actually said something this round. */
    fun worthWriting(results: List<MemberTurnResult>): Boolean = spoken(results).size >= 2

    suspend fun write(conversationId: Uuid, question: String, anchorId: Uuid?, results: List<MemberTurnResult>, names: Map<Uuid, String>) {
        val answers = spoken(results).map { names[it.member].orEmpty() to it.text }
        if (answers.size < 2) return
        // A room bridged to someone else's chat never builds on the standing before (an older
        // build's could be about a standup, or built on one); its turns show none anyway.
        val conversation = engine.getConversationFlow(conversationId).value
        val bridged = me.rerere.rikkahub.data.ai.tools.boundToOthersTelegramChat(conversationId)
        val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
        // The fast model, else the host's own: the dissent mark and "Hear X out" read this card.
        val host = conversation.roomHostId ?: conversation.assistantId
        val ownModel = conversation.roomConfig.modelOf(host) ?: settings.getAssistantById(host)?.chatModelId ?: settings.chatModelId
        val quick = roomQuickModel(settings, ownModel, LIMITS) ?: return
        val previous = if (bridged) null else conversation.roomConfig.standing
        val prompt = RoomStanding.prompt(engine.roomOwnerName(), question, answers, previous)
        val ask: suspend () -> String? = {
            withTimeoutOrNull(quick.timeoutMs) {
                engine.providerManager.getProviderByType(quick.provider).generateBackgroundText(
                    source = "room_standing",
                    conversationId = conversationId.toString(),
                    providerSetting = quick.provider,
                    messages = listOf(UIMessage.user(prompt)),
                    params = backgroundTextGenerationParams(quick.model, quick.reasoning).copy(maxTokens = quick.maxTokens),
                ).message.toText()
            }
        }
        val raw = runCatching { ask() }
            .onFailure { Log.w(TAG, "room standing failed", it) }
            .getOrNull() ?: return
        val standing = RoomStanding.parse(raw, anchorId?.toString())?.takeIf { !it.isEmpty } ?: return
        engine.updateConversationState(conversationId) { conv ->
            conv.copy(roomConfig = conv.roomConfig.copy(standing = standing))
        }
        engine.persistLiveState(conversationId)
    }

    private fun spoken(results: List<MemberTurnResult>): List<MemberTurnResult> =
        results.filter { it.outcome == TurnOutcome.Spoke && it.text.isNotBlank() }.distinctBy { it.member }

    private companion object {
        const val TAG = "ChatRoomStanding"
        val LIMITS = RoomQuickLimits(
            fastTimeoutMs = 12_000L,
            ownTimeoutMs = 20_000L,
            tokens = 300,
            thinkingTimeoutMs = 30_000L,
            thinkingTokens = 3_000,
        )
    }
}
