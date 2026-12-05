package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ContextCompactionPresentation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.isDailyBriefTurn
import kotlin.uuid.Uuid

/**
 * A display-only grouping of assistant nodes separated by automatic context compression.
 *
 * Generation still retains every node independently, which keeps tool replay and provider
 * history correct. The UI renders the cards and continuation text as one assistant message.
 */
internal data class AutoCompactionMessageGroup(
    val nodes: List<MessageNode>,
) {
    init {
        require(nodes.isNotEmpty())
    }

    val id: Uuid = nodes.first().id
    val terminalNode: MessageNode = nodes.last()

    val displayMessage: UIMessage = terminalNode.currentMessage.copy(
        parts = nodes.flatMap { it.currentMessage.parts },
        annotations = nodes.flatMap { it.currentMessage.annotations },
        createdAt = nodes.first().currentMessage.createdAt,
    )
}

/**
 * Resolve a message node id to the CHAT-LIST index of the compaction group
 * that contains it. The list is indexed by groups, so a raw node index lands past its
 * group in compacted conversations (the favorites jump scrolled to the wrong item).
 */
internal fun List<MessageNode>.compactionGroupIndexOf(nodeId: Uuid): Int =
    visibleInChat().groupAutomaticCompactionMessages()
        .indexOfFirst { group -> group.nodes.any { it.id == nodeId } }

/**
 * The nodes the chat shows. A message the app wrote itself to drive a run (UIMessage.appOrigin:
 * a scheduled job's task, a sub-agent's brief...) stays out of view; the model still reads it.
 * Rooms: an aside's line is the one app-written message that shows (a quiet centred line).
 */
internal fun List<MessageNode>.visibleInChat(): List<MessageNode> =
    filterNot { it.currentMessage.hiddenInChat() || it.currentMessage.isFoldedRoomCopy() }

private fun UIMessage.hiddenInChat(): Boolean = isAppWritten() && !me.rerere.rikkahub.room.RoomAside.isLine(this)

/** Rooms: a near-copy shown folded under the reply it repeats ("Rex agrees"). */
internal fun UIMessage.isFoldedRoomCopy(): Boolean =
    annotations.any { it is me.rerere.ai.ui.UIMessageAnnotation.RoomTurn && it.reason == "duplicate" }

internal fun UIMessage.isAppWritten(): Boolean = role == MessageRole.USER && appOrigin != null

/**
 * For each shown group, the Daily brief turn hidden right before it, or null: the chat opens that
 * brief's reply with a dated divider in place of the turn. The divider rides the group's own row,
 * so list indices (jumps, favorites) never shift. A brief with no reply yet has no row to ride.
 */
internal fun List<MessageNode>.dailyBriefTurnsBefore(groups: List<AutoCompactionMessageGroup>): List<UIMessage?> {
    val groupStarts = groups.mapTo(HashSet()) { it.id }
    val byGroup = HashMap<Uuid, UIMessage>()
    var pending: UIMessage? = null
    for (node in this) {
        val message = node.currentMessage
        if (message.isDailyBriefTurn()) {
            pending = message
        } else if (!message.hiddenInChat() && !message.isFoldedRoomCopy()) {
            if (node.id in groupStarts) pending?.let { byGroup[node.id] = it }
            pending = null
        }
    }
    return groups.map { byGroup[it.id] }
}

/**
 * Groups the nodes for display. A group whose nodes are the same instances as the group at the
 * same place in [previous] is reused as it is: a new group builds a new display message, and
 * while a reply streams every message on screen was drawn again for each chunk.
 */
internal fun List<MessageNode>.groupAutomaticCompactionMessages(
    previous: List<AutoCompactionMessageGroup> = emptyList(),
): List<AutoCompactionMessageGroup> {
    if (isEmpty()) return emptyList()

    val groups = mutableListOf<AutoCompactionMessageGroup>()
    var index = 0
    while (index < size) {
        val groupedNodes = mutableListOf(this[index])
        while (
            groupedNodes.last().currentMessage.role == MessageRole.ASSISTANT &&
            ContextCompactionPresentation.hasDisplayTool(groupedNodes.last().currentMessage) &&
            index + 1 < size &&
            this[index + 1].currentMessage.role == MessageRole.ASSISTANT
        ) {
            index++
            groupedNodes += this[index]
        }
        val same = previous.getOrNull(groups.size)?.takeIf { old ->
            old.nodes.size == groupedNodes.size && old.nodes.indices.all { old.nodes[it] === groupedNodes[it] }
        }
        groups += same ?: AutoCompactionMessageGroup(groupedNodes)
        index++
    }
    return groups
}
