package me.rerere.rikkahub.service.bubble

import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** How long a finished reply's bubble stays (showing "done") before it goes. */
internal const val BUBBLE_DONE_SHOW_MS = 4_000L

/** A failed reply's bubble stays longer: it is news the owner should not miss. */
internal const val BUBBLE_FAILED_SHOW_MS = 12_000L

/** What a bubble's reply is doing. */
internal enum class BubbleState { WRITING, NEEDS_YOU, FAILED, DONE }

internal sealed interface BubbleView {
    data object Hidden : BubbleView

    /** The bubble for [conversationId]: writing ([running]) or ended in [state]; [more] other chats running. */
    data class Shown(
        val conversationId: Uuid,
        val running: Boolean,
        val more: Int,
        val state: BubbleState = if (running) BubbleState.WRITING else BubbleState.DONE,
    ) : BubbleView
}

/**
 * The floating reply bubble: shown over other apps while a reply is writing and the app is
 * away (the newest chat, "+N" for the others). After it ends: amber for as long as a step
 * waits for the owner's OK, red for [BUBBLE_FAILED_SHOW_MS] when it failed, "done" for
 * [BUBBLE_DONE_SHOW_MS]. Never when switched off, without "display over other apps", while the
 * app is open, or for a reply whose bubble was dragged away.
 */
internal fun bubbleView(
    enabled: Boolean,
    permitted: Boolean,
    appInForeground: Boolean,
    running: List<Uuid>,
    done: Map<Uuid, Long>,
    nowMs: Long,
    dismissed: Set<Uuid> = emptySet(),
    needsYou: Set<Uuid> = emptySet(),
    failed: Map<Uuid, Long> = emptyMap(),
): BubbleView {
    if (!enabled || !permitted || appInForeground) return BubbleView.Hidden
    val writing = running.filterNot { it in dismissed }
    if (writing.isNotEmpty()) return BubbleView.Shown(writing.last(), running = true, more = writing.size - 1)
    needsYou.firstOrNull { it !in dismissed }?.let {
        return BubbleView.Shown(it, running = false, more = 0, state = BubbleState.NEEDS_YOU)
    }
    failed.entries
        .filter { it.key !in dismissed && nowMs - it.value < BUBBLE_FAILED_SHOW_MS }
        .maxByOrNull { it.value }
        ?.let { return BubbleView.Shown(it.key, running = false, more = 0, state = BubbleState.FAILED) }
    val recent = done.entries
        .filter { it.key !in dismissed && nowMs - it.value < BUBBLE_DONE_SHOW_MS }
        .maxByOrNull { it.value }
        ?: return BubbleView.Hidden
    return BubbleView.Shown(recent.key, running = false, more = 0)
}

/** How a reply that just ended stands: waiting for the owner, failed, or done. */
internal fun endedState(lastReply: me.rerere.ai.ui.UIMessage?): BubbleState = when {
    lastReply == null -> BubbleState.DONE
    // The turn ended with the owner's message still last: it failed before writing anything.
    lastReply.role != me.rerere.ai.core.MessageRole.ASSISTANT -> BubbleState.FAILED
    lastReply.parts.any { it is UIMessagePart.Tool && it.isPending } -> BubbleState.NEEDS_YOU
    lastReply.stopReason == "failed" -> BubbleState.FAILED
    // A room member whose call failed ends the round on its failure marker.
    me.rerere.rikkahub.room.RoomPass.isFailure(lastReply) -> BubbleState.FAILED
    else -> BubbleState.DONE
}

/**
 * Only the owner's own chats get a bubble: not a scheduled job, sub-agent or browser run (headless),
 * nor a hidden check chat (the same rule the reply notifications follow).
 */
internal fun isBubbleChat(headless: Boolean, conversation: me.rerere.rikkahub.data.model.Conversation): Boolean =
    !headless && me.rerere.rikkahub.service.chat.postsChatNotifications(conversation) &&
        !me.rerere.rikkahub.data.lock.LockedChats.isLocked(conversation.id.toString())

/** A bubble would have shown but "display over other apps" is off: the chat offers to turn it on. */
internal fun bubbleWantsPermission(
    enabled: Boolean,
    permitted: Boolean,
    appInForeground: Boolean,
    running: List<Uuid>,
): Boolean = enabled && !permitted && !appInForeground && running.isNotEmpty()

/** Sends a quick reply typed from the bubble to that chat; false (nothing sent) when blank. */
internal fun sendQuickReply(
    conversationId: Uuid,
    text: String,
    send: (Uuid, List<UIMessagePart>) -> Unit,
): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    send(conversationId, listOf(UIMessagePart.Text(trimmed)))
    return true
}
