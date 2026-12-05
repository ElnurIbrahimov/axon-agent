package me.rerere.rikkahub.room

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * Who a message that names nobody goes on with: the member he was just talking to. People answer
 * whoever they were just talking to; a room that handed every such message to the host made one
 * character "the assistant" and the others extras ("haha really?" after Leonie spoke got Marianne).
 *
 * "Just talking to" means the last exchange, and nothing since: his previous message and the
 * replies after it involved exactly one member (he named her or replied to her, or she alone
 * answered). A bare "ok" or "haha" in between that nobody answered is looked past. Anything else
 * (a second member speaking, a whisper, a worker's result or another message the app wrote, a
 * message to the whole group) means there is no one person, and the host takes it as before.
 */
object RoomFollowUp {

    /** The member [before] (the messages before his new one, oldest first) leaves him talking to; null = nobody in particular. */
    fun target(
        before: List<UIMessage>,
        members: List<Uuid>,
        hostId: Uuid,
        names: Map<Uuid, String>,
        ownerName: String,
    ): Uuid? {
        val involved = LinkedHashSet<Uuid>()
        for (message in before.asReversed()) {
            when (message.role) {
                MessageRole.ASSISTANT -> {
                    if (RoomProjection.whisperFor(message, hostId) != null) return null
                    // A pass or an empty turn showed nothing.
                    if (message.toText().isBlank()) continue
                    involved += message.speakerId ?: hostId
                    if (involved.size > 1) return null
                }
                MessageRole.USER -> {
                    if (!RoomProjection.isOwnerTurn(message) || RoomProjection.whisperFor(message, hostId) != null) return null
                    val text = message.toText()
                    if (RoomVocative.toEveryone(text) || RoomMention.mentions(text, members, names).any { it.everyone }) return null
                    involved += addressed(message, text, members, names)
                    val bareAck = involved.isEmpty() &&
                        RoomAck.isAckOnly(text, message.hasAttachments(), names.values, ownerName)
                    if (bareAck) continue
                    return involved.singleOrNull()?.takeIf { it in members }
                }
                else -> continue
            }
        }
        return involved.singleOrNull()?.takeIf { it in members }
    }

    /**
     * The last thing a member said in the room with words, not a whisper's answer, as
     * (speaker, text): an "ok" right after it asked something answers it.
     */
    fun lastAgent(messages: List<UIMessage>, hostId: Uuid): Pair<Uuid, String>? = messages
        .lastOrNull { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() && RoomProjection.whisperFor(it, hostId) == null }
        ?.let { (it.speakerId ?: hostId) to it.toText() }

    /** Whom his [message] was for: the member he replied to, and every member he named. */
    private fun addressed(message: UIMessage, text: String, members: List<Uuid>, names: Map<Uuid, String>): List<Uuid> =
        listOfNotNull(repliedTo(message)) +
            RoomMention.mentions(text, members, names).mapNotNull { it.member } +
            RoomVocative.addressed(text, members, names)

    private fun repliedTo(message: UIMessage): Uuid? = message.annotations
        .filterIsInstance<UIMessageAnnotation.RoomTurn>()
        .firstOrNull { it.reason == RoomProjection.REPLY_REASON }
        ?.addressedBy
        ?.let { raw -> runCatching { Uuid.parse(raw) }.getOrNull() }

    private fun UIMessage.hasAttachments(): Boolean = parts.any { it !is UIMessagePart.Text }
}
