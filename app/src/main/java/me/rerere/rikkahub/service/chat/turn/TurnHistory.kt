package me.rerere.rikkahub.service.chat.turn

import android.util.Log
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.CompactedMessageView
import me.rerere.rikkahub.data.ai.ContextCompactionView
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.AuxJobKind
import me.rerere.rikkahub.service.ChatErrorOrigin
import me.rerere.rikkahub.service.ConversationSession

private const val TAG = "ChatService"

/** What a turn takes from its chat: the messages the loop starts from, and the notes for its prompt. */
internal class TurnHistory(
    val conversation: Conversation,
    val session: ConversationSession,
    val view: TurnView,
    val messagesForGeneration: List<UIMessage>,
    /** A regenerate: the node its answer becomes a version of. */
    val regenerateNodeId: Uuid?,
    val continuitySnippet: String?,
    val systemAddendum: String?,
)

/** Reads the chat for a turn: checks it, folds what a compaction covers, shapes a room member's view. */
internal class TurnHistoryLoader(private val host: TurnHost, private val ctx: TurnContext) {
    private val conversationId = ctx.conversationId
    private val settings = ctx.settings
    private val assistant = ctx.assistant
    private val model = ctx.model
    private val othersTurn = ctx.othersTurn
    private val messageRange = ctx.attempt.messageRange
    private val continueReplyId = ctx.attempt.continueReplyId
    private val roomTurn = ctx.attempt.roomTurn

    /** Null: an MCP server's name cannot be used, which is reported here; the turn then ends at once. */
    suspend fun load(): TurnHistory? {
        // Clears any reply chips an older build stored on the conversation.
        // A room round clears these once; a member writing a stale snapshot would erase a peer.
        if (roomTurn == null) {
            host.mutations.updateConversation(conversationId, ctx.initialConversation.copy(chatSuggestions = emptyList()))
        }

        // memory tool
        if (!model.abilities.contains(ModelAbility.TOOL)) {
            if (ctx.useExternalWebSearch || host.mcpManager.getAllAvailableTools(assistant.id).isNotEmpty()) {
                host.addError(
                    IllegalStateException(host.context.getString(R.string.tools_warning)),
                    conversationId,
                    title = host.context.getString(R.string.error_title_tool_unavailable),
                    origin = ChatErrorOrigin.WARNING,
                )
            }
        }

        // check invalid messages (a room round does this once, before anyone is writing)
        if (roomTurn == null) host.approval.checkInvalidMessages(conversationId)
        val conversation = host.getConversationFlow(conversationId).value

        try {
            host.chatToolFactory.validateMcpServerNames(assistant.id)
        } catch (error: InvalidMcpServerNamesException) {
            if (roomTurn == null) host.sessionOf(conversationId)?.messageQueue?.pause() else roomTurn.failure = error
            host.addError(
                error = IllegalStateException(
                    host.context.getString(
                        R.string.error_mcp_invalid_server_name,
                        error.names.joinToString(", "),
                    )
                ),
                conversationId = conversationId,
            )
            return null
        }

        // start generating
        val session = host.getOrCreateSession(conversationId)
        val compactedMessageView = turnStartView(conversation, session)
        val messagesForGeneration = shapedMessages(conversation, compactedMessageView)
        // A regenerate's new answer becomes a version of the node right after the range it was
        // cut from. Named by id here, from the snapshot the context was cut from, so a chat
        // that changes while the answer is written cannot move it to another node.
        val regenerateNodeId = messageRange?.let { range -> conversation.messageNodes.getOrNull(range.endInclusive + 1)?.id }
        // The per-speaker view is not computed here. It is a REQUEST shape (peers labelled,
        // silent turns dropped) and this list is also what the loop emits and what
        // `applyStreamedMessages` writes back, so it must hold the stored messages as they
        // are. GenerationLoop applies it inside buildWireMessages instead; the specification
        // travels in the room context (TurnInputs).
        // F11: persistent continuity context for interactive chats (headless runs skip
        // it — a cron job must not be told it "knows" the user). Combined with the
        // runtime addendum so both reach the system prompt through one channel. Not for
        // someone else either: a room bridged to another person's chat is not headless.
        val continuitySnippet = if (
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) || othersTurn
        ) {
            null
        } else {
            runCatching { host.companionPreferences.snippetFor(assistant.id.toString()) }
                .onFailure { Log.w(TAG, "companion snippet read failed", it) }
                .getOrNull()
        }
        // Memory plan 2 - an armed topic intention his message touches adds one line here, in
        // the volatile half (never the cached prefix); a mention of an open one counts as seen.
        // Interactive chats only: not headless, not incognito, not rooms.
        // Not someone else's turn either: no intention of his in their prompt, and their message
        // never marks his intentions as seen (onOwnerTurn is not called).
        val intentionLine = if (
            me.rerere.rikkahub.data.ai.tools.HeadlessConversations.isHeadless(conversationId) ||
            conversation.isEphemeral || conversation.roomMode.isRoom || othersTurn
        ) {
            null
        } else {
            me.rerere.rikkahub.data.intentions.IntentionCueSources.onOwnerTurn(
                conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.toText(),
            )
        }
        // The continuity note goes apart (generateText's continuityNote): its counts move every turn.
        val systemAddendum = listOfNotNull(
            me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum.get(conversationId),
            intentionLine,
            // Someone other than the owner: who is talking and what this chat may do.
            me.rerere.rikkahub.data.ai.tools.OTHERS_PROMPT_LINE.takeIf { othersTurn },
        ).joinToString("\n\n").ifBlank { null }
        return TurnHistory(
            conversation = conversation,
            session = session,
            view = TurnView(compactedMessageView),
            messagesForGeneration = messagesForGeneration,
            regenerateNodeId = regenerateNodeId,
            continuitySnippet = continuitySnippet,
            systemAddendum = systemAddendum,
        )
    }

    private suspend fun turnStartView(conversation: Conversation, session: ConversationSession): CompactedMessageView? =
        if (roomTurn != null) {
            // Several members at once must not each compact the room: they read the stored
            // compaction (the round compacts once before it starts).
            host.compactionController.loadCompactedMessageView(conversation)
        } else if (messageRange == null) {
            try {
                // Its whole-chat estimate (and a summary request when one is due) runs off Main (B9).
                withContext(Dispatchers.IO) {
                    host.compactionController.prepareMessagesForGeneration(
                        conversation = conversation,
                        settings = settings,
                        assistant = assistant,
                        model = model,
                        processingStatus = session.processingStatus,
                        // A Continue picks up the reply it would fold; its own steps compact as usual.
                        atTurnStart = continueReplyId == null,
                    )
                }.also { view ->
                    // The same card and memory pass as a compaction made after a tool step.
                    view.newlyCreatedAutoCompaction?.let { compaction ->
                        conversation.currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT }?.let { source ->
                            host.compactionController.attachAutomaticCompactionPresentation(
                                conversationId = conversationId,
                                messageId = source.id,
                                compaction = compaction,
                            )
                        }
                        val distillHeadless = me.rerere.rikkahub.data.ai.tools.HeadlessConversations
                            .isHeadless(conversationId)
                        // A summary of a chat someone else is in is their words, never his memories.
                        if (!othersTurn) host.launchAuxJob(conversationId, AuxJobKind.COMPACTION_DISTILL) {
                            host.aux.distillMemoriesFromCompaction(
                                conversationId,
                                assistant,
                                compaction.summary,
                                headlessAtSchedule = distillHeadless,
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // A failed summary must not cost the turn: send it as it stands (the
                // context-limit retry still compacts if the provider refuses it).
                Log.w(TAG, "Turn-start compaction failed; continuing without it", e)
                host.compactionController.loadCompactedMessageView(conversation)
            }
        } else {
            // Regenerating an assistant message: request the compacted view clipped to this
            // range so the request matches what a normal turn would have sent, instead of
            // the full raw history (RC1). loadCompactedMessageView resolves and, if stale,
            // clears the stored compaction exactly as the normal path does - reused here
            // rather than duplicated.
            ContextCompactionView.buildForRange(
                conversation = conversation,
                compaction = host.compactionController.loadCompactedMessageView(conversation).compaction,
                endExclusive = messageRange.endInclusive + 1,
            )
        }

    private fun shapedMessages(conversation: Conversation, compactedMessageView: CompactedMessageView?): List<UIMessage> {
        val unshapedMessages = if (messageRange != null) {
            compactedMessageView?.messages
                // The raw range still holds display-only cards (a compaction notice); every
                // other path strips them, so this one must too or the card reaches the model.
                ?: me.rerere.rikkahub.data.ai.ContextCompactionPresentation.stripDisplayTools(
                    conversation.currentMessages.subList(
                        messageRange.start,
                        messageRange.endInclusive + 1,
                    ),
                )
        } else {
            compactedMessageView!!.messages
        }
        // A room bridged to someone else's chat: the turn reads the room through RoomHistory,
        // once, here where its messages are loaded (its compacted view or its context slice):
        // no standup rounds, judged on the whole room, and no stored summary made over one.
        // Everything below, the projection and the cue included, reads this list.
        val roomMessages = if (roomTurn != null && othersTurn) {
            me.rerere.rikkahub.room.RoomHistory.forOthersTurn(
                me.rerere.rikkahub.data.ai.ContextCompactionView.withoutStandupSummary(unshapedMessages, compactedMessageView, conversation),
                conversation.currentMessages,
            )
        } else {
            unshapedMessages
        }
        return roomTurn?.shapeInput(roomMessages) ?: roomMessages
    }
}
