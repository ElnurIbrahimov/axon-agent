package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.finishReasoning
import kotlin.uuid.Uuid

/*
 * Rooms: several members write into one conversation at the same time. The positional merge
 * (`updateCurrentMessages`) maps "the message at index N" to node N, so two members starting from
 * the same history both wrote index N and the second reply became a VERSION of the first. These
 * writes go by message id instead: a member only ever touches its own messages.
 */

/**
 * Writes [own] by id: a known id is replaced in place (whichever node and version holds it), an
 * unknown id becomes a new node at the end. Never adds a version, never moves a node, so nodes
 * appear in the order their first visible text arrived.
 */
fun Conversation.upsertRoomMessages(own: List<UIMessage>): Conversation {
    if (own.isEmpty()) return this
    val wanted = own.mapTo(HashSet()) { it.id }
    val nodes = messageNodes.toMutableList()
    val at = HashMap<Uuid, Pair<Int, Int>>()
    nodes.forEachIndexed { n, node ->
        node.messages.forEachIndexed { m, message ->
            if (message.id in wanted) at.putIfAbsent(message.id, n to m)
        }
    }
    var changed = false
    for (message in own) {
        val location = at[message.id]
        if (location == null) {
            nodes += message.toMessageNode()
            at[message.id] = nodes.lastIndex to 0
            changed = true
            continue
        }
        val (n, m) = location
        if (nodes[n].messages[m] != message) {
            nodes[n] = nodes[n].copy(messages = nodes[n].messages.toMutableList().also { it[m] = message })
            changed = true
        }
    }
    return if (changed) copy(messageNodes = nodes) else this
}

/** Removes the nodes whose only message is one of [ids] (a reply that turned out to be a pass). */
fun Conversation.removeRoomMessages(ids: Set<Uuid>): Conversation {
    if (ids.isEmpty()) return this
    val kept = messageNodes.filterNot { node -> node.messages.size == 1 && node.messages.single().id in ids }
    return if (kept.size == messageNodes.size) this else copy(messageNodes = kept)
}

/** Applies [transform] to the message with [id], wherever it is. */
fun Conversation.updateRoomMessage(id: Uuid, transform: (UIMessage) -> UIMessage): Conversation {
    var changed = false
    val nodes = messageNodes.map { node ->
        if (node.messages.none { it.id == id }) {
            node
        } else {
            node.copy(
                messages = node.messages.map { message ->
                    if (message.id == id) transform(message).also { if (it != message) changed = true } else message
                }
            )
        }
    }
    return if (changed) copy(messageNodes = nodes) else this
}

/** Closes open reasoning on these messages only (a peer may still be thinking). */
fun Conversation.finishReasoningOn(ids: Set<Uuid>): Conversation {
    if (ids.isEmpty()) return this
    var result = this
    ids.forEach { id -> result = result.updateRoomMessage(id) { it.finishReasoning() } }
    return result
}

/** Marks one member's half-written reply failed (Continue and Retry then offer themselves). */
fun Conversation.stampFailedById(id: Uuid?): Conversation {
    if (id == null) return this
    return updateRoomMessage(id) { message ->
        if (message.stopReason != null) message else message.copy(stopReason = "failed")
    }
}
