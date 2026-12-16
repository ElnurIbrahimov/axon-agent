package me.rerere.rikkahub.web.routes

import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.ui.components.subagent.LiveChildCost
import me.rerere.rikkahub.ui.components.subagent.liveChildCost
import me.rerere.rikkahub.ui.components.subagent.plusChildCost
import me.rerere.rikkahub.ui.components.subagent.settledSubAgentCost
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.dto.CostDto

// What a web chat shows beside its messages, read the way the phone reads it: the memories a
// reply's prompt carried (the memory chip's sheet) and what the chat's sub-agents spent (part of
// the chat's cost in the header).

/** One memory a reply's prompt carried, as the memory chip's sheet lists it. */
@Serializable
data class RecalledMemoryDto(
    val id: Int,
    val content: String,
    val pinned: Boolean,
)

/** The memories [message]'s prompt carried, each once, in the order they were recalled. */
internal fun recalledMemoryIds(message: UIMessage): List<Int> =
    message.annotations.filterIsInstance<UIMessageAnnotation.RecalledMemory>()
        .flatMap { it.ids }
        .distinct()

/** [memories] in the order of [ids]; one that is no longer on the phone is left out. */
internal fun recalledMemoryDtos(ids: List<Int>, memories: List<AssistantMemory>): List<RecalledMemoryDto> {
    val byId = memories.associateBy { it.id }
    return ids.mapNotNull { id -> byId[id]?.let { RecalledMemoryDto(id = it.id, content = it.content, pinned = it.pinned) } }
}

/**
 * What the memory chip under [messageId] opens: the memories that reply's prompt carried. The
 * message is looked up in the [live] chat first (a reply still being written is not saved yet),
 * then in the [stored] one.
 */
internal suspend fun webRecalledMemories(
    live: Conversation?,
    stored: suspend () -> Conversation?,
    memoriesById: suspend (List<Int>) -> List<AssistantMemory>,
    messageId: Uuid,
): List<RecalledMemoryDto> {
    val message = live.findMessage(messageId)
        ?: stored().findMessage(messageId)
        ?: throw NotFoundException("Message not found")
    val ids = recalledMemoryIds(message)
    return recalledMemoryDtos(ids, memoriesById(ids))
}

private fun Conversation?.findMessage(id: Uuid): UIMessage? =
    this?.messageNodes?.asSequence()?.flatMap { it.messages }?.firstOrNull { it.id == id }

/**
 * What a chat's sub-agents spent, as the phone's header adds it to the chat's own cost: the
 * finished ones' chats priced ([settled]), plus the live tally of those still at work, which is an
 * estimate. Nothing spent is $0.
 */
internal fun childCostDto(settled: CostEstimate?, live: LiveChildCost): CostDto {
    val running = live.runningUsd.takeIf { it > 0.0 }?.let { CostEstimate(it, estimated = true) }
    val total = plusChildCost(settled, running)
    return CostDto(usd = total?.usd ?: 0.0, estimated = total?.estimated ?: false)
}

/** [childCostDto] for [chatId], from the run ledger and the sub-agents at work now. */
internal suspend fun webChildCost(
    chatId: Uuid,
    ledgerRepo: AgentRunRepository,
    conversationRepo: ConversationRepository,
    liveMembers: Collection<MemberLive>,
    modelFor: (Uuid?) -> Model?,
): CostDto {
    val id = chatId.toString()
    val live = liveChildCost(liveMembers, id)
    return childCostDto(settledSubAgentCost(id, live.runningIds, ledgerRepo, conversationRepo, modelFor), live)
}
