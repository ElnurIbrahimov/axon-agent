package me.rerere.rikkahub.room

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.abs

/**
 * His quick burst ("hey" … "Leoni?"): his messages in a row, a few seconds apart, with nothing
 * from a member between them, read as one message by the round that answers the last of them.
 * His new message drops a round's members that have shown nothing yet, so the round for the
 * burst's last message is the one that answers all of it.
 */
object RoomBurst {

    /**
     * The burst that ends at [anchorIndex] (an owner message), oldest first. A member's turn that
     * showed no words (dropped by his next message) or a pass marker does not split it; any
     * member's words, an app-written message, a whisper, a reply or "Hear X out" before the last
     * message, or a gap over [WINDOW_MS] does.
     */
    fun of(messages: List<UIMessage>, anchorIndex: Int): List<UIMessage> {
        val anchor = messages.getOrNull(anchorIndex) ?: return emptyList()
        val whisper = anchor.annotations.any { it is UIMessageAnnotation.RoomTurn && it.reason == RoomProjection.WHISPER_REASON }
        if (!RoomProjection.isOwnerTurn(anchor) || whisper) return listOf(anchor)
        val burst = ArrayDeque(listOf(anchor))
        var later = anchor
        var index = anchorIndex - 1
        while (index >= 0 && burst.size < MAX_MESSAGES) {
            val message = messages[index]
            when {
                RoomPass.isDropped(message) || isBlankTurn(message) -> Unit
                RoomProjection.isOwnerTurn(message) && message.annotations.none { it is UIMessageAnnotation.RoomTurn } &&
                    close(message, later) -> {
                    burst.addFirst(message)
                    later = message
                }
                else -> break
            }
            index--
        }
        return burst.toList()
    }

    /** The burst's words, one message per line. */
    fun text(burst: List<UIMessage>): String = burst.joinToString("\n") { it.toText().trim() }.trim()

    private fun isBlankTurn(message: UIMessage): Boolean =
        message.role == MessageRole.ASSISTANT && message.parts.none { it is UIMessagePart.Tool } && message.toText().isBlank()

    private fun close(earlier: UIMessage, later: UIMessage): Boolean {
        val zone = TimeZone.currentSystemDefault()
        val gap = later.createdAt.toInstant(zone).toEpochMilliseconds() - earlier.createdAt.toInstant(zone).toEpochMilliseconds()
        return abs(gap) <= WINDOW_MS
    }

    /** His messages this far apart (or closer) are one burst. */
    const val WINDOW_MS = 8_000L

    /** At most this many of his messages make one burst. */
    const val MAX_MESSAGES = 5
}
