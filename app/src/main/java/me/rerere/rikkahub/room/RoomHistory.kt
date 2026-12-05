package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/**
 * The one way someone else's turn in a room bridged to their Telegram chat (isOthersTurn) reads
 * the room's history.
 *
 * The app's standup rounds carry his day (to-dos, journal calls, failed jobs). A standup round is
 * the standup message and everything after it up to the next user message (the members' replies),
 * and it is judged on the WHOLE room, so a slice that starts inside a round (a compaction's kept
 * tail, a context limit, Compress's last 32) loses its replies too.
 *
 * It is applied where a turn loads the room, once, and every reader works from what it returns:
 *  - the round's plan ([forOthersTurn] on the conversation): who answers, follow-ups, the reply
 *    and Hear-out quotes, the recent lines the selector reads;
 *  - each member's turn ([forOthersTurn] on the loaded view): its compacted view or context slice,
 *    from which the projection, the cue and the rest of the request are built.
 */
object RoomHistory {

    /** The ids of [room]'s standup rounds (the standup and the replies up to the next user message). */
    fun standupRoundIds(room: List<UIMessage>): Set<Uuid> {
        var inStandup = false
        val ids = HashSet<Uuid>()
        room.forEach { message ->
            if (message.role == MessageRole.USER) inStandup = message.appOrigin == RoomDaily.STANDUP_ORIGIN
            if (inStandup) ids += message.id
        }
        return ids
    }

    /** [view], any part of [room] (a compacted view or a slice), without [room]'s standup rounds. */
    fun forOthersTurn(view: List<UIMessage>, room: List<UIMessage>): List<UIMessage> {
        val hidden = standupRoundIds(room)
        if (hidden.isEmpty()) return view
        return view.filterNot { it.id in hidden }
    }

    /** [conversation] as the round's plan reads it in someone else's turn: without its standup rounds. */
    fun forOthersTurn(conversation: Conversation): Conversation {
        val hidden = standupRoundIds(conversation.currentMessages)
        if (hidden.isEmpty()) return conversation
        return conversation.copy(messageNodes = conversation.messageNodes.filterNot { it.currentMessage.id in hidden })
    }
}
