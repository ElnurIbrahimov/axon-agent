package me.rerere.rikkahub.service.chat

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.ai.ui.SplitPositionItem
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.usage.generateBackgroundText
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.service.backgroundTextGenerationParams
import me.rerere.rikkahub.data.model.updateRoomMessage
import me.rerere.rikkahub.room.MemberTurnResult
import me.rerere.rikkahub.room.RoomSplit
import me.rerere.rikkahub.room.TurnOutcome
import me.rerere.rikkahub.room.WakeReason
import kotlin.uuid.Uuid

/**
 * After a round where the owner asked for a choice and two or more agents answered: one cheap
 * call to the fast model says whether they back different options. If so, the round's last
 * answer carries the positions and the owner decides with one tap.
 */
internal class ChatRoomSplit(private val engine: RoomHost) {

    /** Whether this round is worth asking about (no model call otherwise). */
    fun worthChecking(question: String?, results: List<MemberTurnResult>): Boolean {
        if (question == null || !RoomSplit.looksLikeChoice(question)) return false
        return asked(results).size >= 2
    }

    suspend fun check(conversationId: Uuid, question: String, results: List<MemberTurnResult>, names: Map<Uuid, String>) {
        val answers = asked(results)
        val byName = answers.associate { names[it.member].orEmpty() to (it.member to it.messageId!!) }.filterKeys { it.isNotBlank() }
        if (byName.size < 2) return
        try {
            val settings = me.rerere.rikkahub.data.datastore.loadedSettings(engine.settingsStore.settingsFlow)
            val model = settings.findModelById(settings.fastModelId) ?: return
            val provider = model.findProvider(settings.providers) ?: return
            if (!provider.enabled) return
            val handler = engine.providerManager.getProviderByType(provider)
            val raw = withTimeoutOrNull(JUDGE_TIMEOUT_MS) {
                handler.generateBackgroundText(
                    source = "room_split",
                    conversationId = conversationId.toString(),
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            RoomSplit.prompt(question, answers.map { names[it.member].orEmpty() to it.text })
                        ),
                    ),
                    params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel).copy(maxTokens = JUDGE_TOKENS),
                ).message.toText()
            } ?: return
            val positions = RoomSplit.parse(raw, byName)
            if (positions.isEmpty()) return
            // The card goes under the round's last answer.
            val host = answers.last().messageId!!
            engine.updateConversationState(conversationId) { conv ->
                conv.updateRoomMessage(host) { message ->
                    message.copy(
                        annotations = message.annotations.filterNot { it is UIMessageAnnotation.RoomSplit } +
                            UIMessageAnnotation.RoomSplit(
                                positions = positions.map { SplitPositionItem(it.member.toString(), it.gist, it.messageId.toString()) },
                            ),
                    )
                }
            }
            engine.persistLiveState(conversationId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Advisory only: no card is the same as no split.
            Log.w(TAG, "split check failed", failure)
        }
    }

    /** The answers to the owner's question itself (not hand-offs that followed). */
    private fun asked(results: List<MemberTurnResult>): List<MemberTurnResult> =
        results.filter { it.outcome == TurnOutcome.Spoke && it.messageId != null && it.text.isNotBlank() && it.wake.reason in ASKED_ALL }

    private companion object {
        const val TAG = "ChatRoomSplit"
        const val JUDGE_TIMEOUT_MS = 10_000L
        const val JUDGE_TOKENS = 400
        // Lead first: the lead (HOST or REPLY) and its chime-ins answered the same question.
        val ASKED_ALL = setOf(WakeReason.WAVE, WakeReason.EVERYONE, WakeReason.MENTIONED, WakeReason.HOST, WakeReason.CHIME, WakeReason.REPLY)
    }
}
