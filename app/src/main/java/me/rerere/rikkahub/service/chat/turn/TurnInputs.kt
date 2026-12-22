package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.RoomPromptContext
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.isTrivialRecallQuery
import me.rerere.rikkahub.service.inParallel
import me.rerere.rikkahub.service.runsMemoryRelevanceCheck

/** Rooms: shared memories about the owner each member reads besides its own. */
private const val ROOM_SHARED_MEMORIES = 6

/** What goes to the model besides the chat ([TurnHistory]): memories, tools, the room's part, the caps. */
internal class TurnInputs(
    val turnMemories: List<MemorySnapshot>,
    val turnTools: List<Tool>,
    val roomContext: RoomPromptContext?,
    /** The speaking assistant, with the output cap of a room's side talk. */
    val turnAssistant: Assistant,
    val tokenBudgetBaseline: Long,
)

internal class TurnInputsBuilder(
    private val host: TurnHost,
    private val ctx: TurnContext,
    private val history: TurnHistory,
) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val assistant = ctx.assistant
    private val model = ctx.model
    private val othersTurn = ctx.othersTurn
    private val messageRange = ctx.attempt.messageRange
    private val roomWake = ctx.attempt.roomWake
    private val continueReplyId = ctx.attempt.continueReplyId
    private val roomSelfId = ctx.room?.roomSelfId
    private val conversation = history.conversation
    private val messagesForGeneration = history.messagesForGeneration

    // Rooms: this member's own memories that matched the message (set by recall).
    private var roomPrivateMemories: List<me.rerere.rikkahub.data.model.AssistantMemory> = emptyList()

    /** Hands [writeBack] the private memories the reply records before the first chunk can arrive. */
    suspend fun build(writeBack: TurnWriteBack): TurnInputs {
        // Memory recall (an embedding call) and tool building (disk reads) do not depend on
        // each other, so they run together instead of one after the other before the reply.
        // The recall (ranking, embedding, the relevance call) is assembled off Main (B9).
        val (turnMemories, turnTools) = inParallel(
            { recall() },
            {
                withContext(Dispatchers.IO) {
                    host.toolAssembly.buildConversationTools(
                        assistant = assistant,
                        conversationId = conversationId,
                        conversation = conversation,
                        model = model,
                        settings = settings,
                        enableWebSearchTools = ctx.useExternalWebSearch,
                    )
                }
            },
        )
        // Rooms: the first few private hits ride the member's turn, and its reply records them.
        val roomPrivateShown = me.rerere.rikkahub.room.RoomPrivateRecall.forCue(roomPrivateMemories)
        writeBack.roomPrivateIds = roomPrivateShown.map { it.id }
        // A room bridged to someone else's chat: the wire leaves out the standup rounds (judged
        // on the whole room) and a stored summary made over one in every member turn, also the
        // ones without a round plan (Regenerate, Continue, the context-limit retry), whose list
        // holds every message as stored.
        val roomHidden = if (othersTurn) {
            me.rerere.rikkahub.room.RoomHistory.standupRoundIds(conversation.currentMessages) +
                listOfNotNull(ContextCompactionView.standupSummaryId(history.view.compactedMessageView, conversation))
        } else {
            emptySet()
        }
        val roomContext = roomContextWith(me.rerere.rikkahub.room.RoomPrivateRecall.lines(roomPrivateShown), roomHidden)
        // Rooms: side talk (a chime-in, a hand-off) gets a small output cap, so brevity holds
        // whatever the persona says. The host, a member the owner named, a reply to him, team
        // work and a Continue keep the member's own cap (RoomReplyLength).
        val turnAssistant = if (roomSelfId == null || roomWake == null || continueReplyId != null) {
            assistant
        } else {
            val ownerText = conversation.currentMessages
                .lastOrNull { me.rerere.rikkahub.room.RoomProjection.isOwnerTurn(it) }
                ?.toText().orEmpty()
            val cap = me.rerere.rikkahub.room.RoomOutputCap.capFor(
                reason = roomWake.reason,
                ownerText = ownerText,
                current = assistant.maxTokens,
                thinkingBudget = me.rerere.rikkahub.room.RoomOutputCap.thinkingBudget(
                    modelThinks = model.abilities.contains(ModelAbility.REASONING),
                    level = assistant.reasoningLevel,
                ),
            )
            if (cap == assistant.maxTokens) assistant else assistant.copy(maxTokens = cap)
        }
        // The cost cap's baseline aggregates the whole chat: computed off Main (B9).
        val tokenBudgetBaseline = if (assistant.tokenBudgetHardCap != null) {
            withContext(Dispatchers.Default) {
                // Only the history the turn builds on: a regenerate leaves the replaced
                // answer and everything after it in the conversation until it finishes.
                (me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(
                    if (messageRange != null) {
                        conversation.currentMessages.subList(0, messageRange.endInclusive + 1)
                    } else {
                        conversation.currentMessages
                    },
                ).totalTokens -
                    me.rerere.rikkahub.costguards.TokenBudgetTracker.aggregate(messagesForGeneration).totalTokens)
                    .coerceAtLeast(0L) +
                    // A re-entered reply's earlier cost is set aside off it while this run writes.
                    (ctx.attempt.reenteredUsage?.let { (it.totalTokens.takeIf { t -> t > 0 } ?: (it.promptTokens + it.completionTokens)).toLong() } ?: 0L)
            }
        } else {
            0L
        }
        return TurnInputs(turnMemories, turnTools, roomContext, turnAssistant, tokenBudgetBaseline)
    }

    private suspend fun recall(): List<MemorySnapshot> = withContext(Dispatchers.IO) {
        val recalled = if (!assistant.enableMemory) {
            emptyList()
        } else run {
            // The recall query is the LAST user message (primary arm);
            // the previous one rides as a separate RRF arm downstream. The old single
            // concatenated vector biased ranking toward the older topic and made the
            // per-message query cache useless (concatenations are never repeated).
            val recentUserTexts = messagesForGeneration
                .filter(me.rerere.rikkahub.room.RoomAside::opensRound)
                .map { msg ->
                    msg.parts.filterIsInstance<UIMessagePart.Text>()
                        .joinToString(" ") { it.text }
                }
                .filter { it.isNotBlank() }
                .takeLast(2)
            val recallQuery = recentUserTexts.lastOrNull().orEmpty().take(2_000)
            val recallQuerySecondary = recentUserTexts.dropLast(1).lastOrNull()?.take(2_000)
            // Rooms: every member recalls for the same owner message at the same moment.
            // One embedding call serves them all (each used to make its own).
            if (roomSelfId != null && !isTrivialRecallQuery(recallQuery)) {
                host.shareRoomQueryEmbedding(conversationId, recallQuery)
            }
            // Trivial turns skip the recall fetch entirely: no
            // embedding call, no full-scope ranking, no stamps for "ok"/"thanks".
            val candidates = if (isTrivialRecallQuery(recallQuery)) {
                // Pinned memories still ride the turn: "pinned" means always in the
                // prompt, and an "ok" used to drop them along with recall.
                host.memoryRepository.pinnedMemories(
                    if (assistant.useGlobalMemory) MemoryRepository.GLOBAL_MEMORY_ID else assistant.id.toString(),
                )
            } else if (assistant.useGlobalMemory) {
                host.memoryRepository.getGlobalMemoriesForInjectionSemantic(
                    recallQuery,
                    secondaryQuery = recallQuerySecondary,
                    conversationKey = conversation.id.toString(),
                )
            } else {
                val own = host.memoryRepository.getMemoriesForInjectionSemantic(
                    assistant.id.toString(),
                    recallQuery,
                    secondaryQuery = recallQuerySecondary,
                    conversationKey = conversation.id.toString(),
                )
                // Rooms: every member also reads a small shared set about the owner (the
                // shared pool), so what one agent learned about him the others know too.
                if (roomSelfId == null) {
                    own
                } else {
                    // What only this member remembers (its own pool, matched to the message).
                    roomPrivateMemories = host.roomPrivateHitsOf(own, conversation.id.toString())
                    val ownIds = own.mapTo(HashSet()) { it.id }
                    own + host.memoryRepository.getGlobalMemoriesForInjectionSemantic(
                        recallQuery,
                        secondaryQuery = recallQuerySecondary,
                        conversationKey = conversation.id.toString(),
                    ).filter { it.id !in ownIds }.take(ROOM_SHARED_MEMORIES)
                }
            }
            // D5 - the relevance check keeps only the memories that help with this message.
            // A room member skips it: every member waited on its own fast-model call
            // before its first word, for the same message. So does a sealed run.
            if (runsMemoryRelevanceCheck(
                    enabled = settings.memoryRelevanceCheck,
                    roomMember = roomSelfId != null,
                    trivialQuery = isTrivialRecallQuery(recallQuery),
                    sealed = me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isSealed(conversationId),
                )
            ) {
                host.checkMemoryRelevance(conversationId, recallQuery, candidates, settings)
            } else {
                candidates
            }
        }
        // The loop receives plain snapshots;
        // the data layer stays behind AgentMemory in :app.
        recalled.map { memory ->
            MemorySnapshot(
                id = memory.id,
                content = memory.content,
                pinned = memory.pinned,
                createdAt = memory.createdAt,
                updatedAt = memory.updatedAt,
                tags = memory.tags,
            )
        }
    }

    // Built once recall has run: what only this member remembers rides its turn's tail.
    private fun roomContextWith(privateKnowledge: List<String>, hidden: Set<Uuid>): RoomPromptContext? = ctx.room?.let { room ->
        me.rerere.rikkahub.room.buildRoomPromptContext(
            room.roomInputs.copy(privateKnowledge = privateKnowledge, hidden = hidden)
        )
    }?.let { context ->
        val speaker = roomSelfId ?: return@let context
        context.copy(nudges = { host.rooms.roomNudgesFor(conversationId, speaker) })
    }
}
