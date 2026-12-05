package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import kotlin.uuid.Uuid

/**
 * "Sum up" under a round where several members spoke: the host writes a short synthesis of it as
 * its own message (a [WakeReason.PANEL_SYNTHESIS] turn, recorded as "summary" on the message).
 */
object RoomSumUp {

    /** The note the host's turn carries (read like the owner's mid-turn notes, at the end of its cue). */
    fun note(ownerName: String): String {
        val owner = RoomOwnerName.label(ownerName)
        return "Sum up the round above for $owner in at most 3 short lines: what the room agrees on, " +
            "where it disagrees (who, and why), and what waits on $owner. No intro, no new opinions, no @names."
    }

    /**
     * The owner message whose round can be summed up: his newest public message, answered in public
     * by two or more members, and not summed up yet. Null otherwise (one voice, a whisper, nothing
     * said, or the summary is already there).
     */
    fun anchorOf(messages: List<UIMessage>, hostId: Uuid): Uuid? {
        val index = messages.indexOfLast(RoomProjection::isOwnerTurn)
        if (index < 0) return null
        val anchor = messages[index]
        if (reasonOf(anchor) == RoomProjection.WHISPER_REASON) return null
        val replies = messages.drop(index + 1).filter { message ->
            message.role == MessageRole.ASSISTANT &&
                !RoomPass.isDropped(message) &&
                message.toText().isNotBlank() &&
                reasonOf(message) != RoomProjection.WHISPER_REASON &&
                reasonOf(message) != FOLDED_REASON
        }
        if (replies.isEmpty() || reasonOf(replies.last()) == SUMMARY_REASON) return null
        val voices = replies.filter { reasonOf(it) != SUMMARY_REASON }.map { it.speakerId ?: hostId }.distinct()
        return anchor.id.takeIf { voices.size >= MIN_VOICES }
    }

    /** The round the owner message [anchorId] started already has the host's summary under it. */
    fun summedUp(messages: List<UIMessage>, anchorId: String?): Boolean {
        if (anchorId == null) return false
        val start = messages.indexOfFirst { it.id.toString() == anchorId }
        if (start < 0) return false
        return messages.asSequence()
            .drop(start + 1)
            .takeWhile { !RoomAside.opensRound(it) }
            .any { reasonOf(it) == SUMMARY_REASON }
    }

    private fun reasonOf(message: UIMessage): String? =
        message.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().firstOrNull()?.reason

    /** How a sum-up turn is recorded on its message ([WakeReason.wire] of PANEL_SYNTHESIS). */
    val SUMMARY_REASON: String = WakeReason.PANEL_SYNTHESIS.wire

    private const val FOLDED_REASON = "duplicate"
    private const val MIN_VOICES = 2
}
