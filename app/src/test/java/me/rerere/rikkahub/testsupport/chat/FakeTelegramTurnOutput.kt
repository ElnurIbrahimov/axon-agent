package me.rerere.rikkahub.testsupport.chat

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.TelegramTurnOutput
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

/**
 * A Telegram chat that records what a turn sent it, one line per call
 * ("send: …", "edit <id>: …", "edit-html <id>: …", "chunked: …" (under the owner's message),
 * "post: …" (a message of its own), "react <id> <emoji>", "approve <tool>", …).
 * Live edits of the placeholder are recorded as "live <id>: …" so [finals] can leave them out.
 * [reactionsWork] false: Telegram refuses every reaction.
 */
internal class FakeTelegramTurnOutput(private val reactionsWork: Boolean = true) : TelegramTurnOutput {
    val events = CopyOnWriteArrayList<String>()

    /** What the turn posted as its answer (everything but typing and live edits). */
    fun finals(): List<String> = events.filter { !it.startsWith("live ") && it != "typing" }

    override suspend fun typing() {
        events += "typing"
    }

    override suspend fun sendMessage(text: String, parseMode: String?) {
        events += "send: $text"
    }

    override suspend fun editMessageText(messageId: Long, text: String, parseMode: String?): Boolean {
        // The live stream edits in HTML; the final notes edit in plain text.
        events += if (parseMode != null) "live $messageId: $text" else "edit $messageId: $text"
        return true
    }

    override suspend fun deleteMessage(messageId: Long) {
        events += "delete $messageId"
    }

    private val nextId = AtomicLong(100)

    override suspend fun sendChunked(text: String, replyToOwner: Boolean): Long? {
        events += if (replyToOwner) "chunked: $text" else "post: $text"
        return nextId.getAndIncrement()
    }

    override suspend fun setReaction(messageId: Long, emoji: String): Boolean {
        events += "react $messageId $emoji"
        return reactionsWork
    }

    override suspend fun editPlaceholderHtml(messageId: Long, text: String) {
        events += "edit-html $messageId: $text"
    }

    override suspend fun sendApprovalPrompt(tool: UIMessagePart.Tool) {
        events += "approve ${tool.toolName}"
    }

    override suspend fun startClarify(conversationId: Uuid, tool: UIMessagePart.Tool) {
        events += "clarify ${tool.toolName}"
    }

    override suspend fun rescueImageFromTurn(conversationId: Uuid, baselineMessageCount: Int): Boolean = false
}
