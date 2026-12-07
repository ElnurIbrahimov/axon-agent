package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/** One stored message_node row: the node, the version that owns it (null = the chat as shown) and its place. */
internal data class PlacedNode(val node: MessageNode, val owner: Uuid?, val index: Int)

/**
 * The chat as shown, then every stashed continuation, each row without its own stashes. The
 * inverse of [rebuildBranches]; this is what message_node stores.
 */
internal fun List<MessageNode>.flattenBranches(): List<PlacedNode> {
    val rows = ArrayList<PlacedNode>(size)
    fun place(nodes: List<MessageNode>, owner: Uuid?) {
        nodes.forEachIndexed { index, node -> rows += PlacedNode(node.copy(branches = emptyMap()), owner, index) }
        nodes.forEach { node -> node.branches.forEach { (variantId, tail) -> place(tail, variantId) } }
    }
    place(this, null)
    return rows
}

/**
 * Rows back into the chat as shown, each node carrying the continuations its versions own.
 * A row whose owner names no version (its version was deleted) is left out.
 */
internal fun rebuildBranches(rows: List<PlacedNode>): List<MessageNode> {
    val byOwner = rows.filter { it.owner != null }.groupBy { it.owner!! }
    val seen = HashSet<Uuid>()
    fun attach(node: MessageNode): MessageNode {
        if (!seen.add(node.id)) return node.copy(branches = emptyMap())
        val stashes = node.messages.mapNotNull { message ->
            byOwner[message.id]?.let { tail -> message.id to tail.sortedBy { it.index }.map { attach(it.node) } }
        }.toMap()
        return node.copy(branches = stashes)
    }
    return rows.filter { it.owner == null }.sortedBy { it.index }.map { attach(it.node) }
}

/** Every node, shown or stashed. */
internal fun Conversation.allNodes(): List<MessageNode> = messageNodes.flattenBranches().map { it.node }

/**
 * The local files [previous] referenced that [next] (and [stillUsed]) no longer do. Only a node
 * the change replaced or removed can have dropped a file, so the whole chat's files are read only
 * when such a node held one: a streamed chunk replaces one node, and every chunk used to rebuild
 * the file list of the whole chat twice.
 */
internal fun filesDroppedBy(previous: Conversation, next: Conversation, stillUsed: Set<String> = emptySet()): List<String> {
    val kept = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MessageNode, Boolean>())
    kept.addAll(next.messageNodes)
    val candidates = previous.messageNodes.filter { it !in kept }
        .flatMapTo(LinkedHashSet()) { node ->
            listOf(node).flattenBranches().flatMap { placed -> placed.node.messages.flatMap { it.parts } }.localFileUrls()
        }
    if (candidates.isEmpty()) return emptyList()
    val used = next.fileUrls
    return candidates.filter { it !in used && it !in stillUsed }
}

/**
 * Shows version [newIndex] of node [nodeIndex]. A node never branched shares its later messages
 * between versions, as chats always did; a branched node keeps each version's own later
 * messages, so the ones shown are stashed under the old version and the new version's return.
 */
fun Conversation.switchVariant(nodeIndex: Int, newIndex: Int): Conversation {
    val node = messageNodes.getOrNull(nodeIndex) ?: return this
    if (newIndex !in node.messages.indices || newIndex == node.selectIndex) return this
    if (!node.branched) return replaceNode(nodeIndex, node.copy(selectIndex = newIndex))
    val oldId = node.currentMessage.id
    val newId = node.messages[newIndex].id
    val tail = messageNodes.drop(nodeIndex + 1)
    val stashes = (node.branches - oldId - newId) + (if (tail.isEmpty()) emptyMap() else mapOf(oldId to tail))
    val shown = node.copy(selectIndex = newIndex, branches = stashes)
    return copy(messageNodes = messageNodes.take(nodeIndex) + shown + node.branches[newId].orEmpty())
}

/** Adds [message] as a new version of node [nodeIndex] and shows it; the later messages stay with the old version. */
fun Conversation.addVariant(nodeIndex: Int, message: UIMessage): Conversation {
    val node = messageNodes.getOrNull(nodeIndex) ?: return this
    val grown = node.copy(messages = node.messages + message, branched = true)
    return replaceNode(nodeIndex, grown).switchVariant(nodeIndex, grown.messages.lastIndex)
}

/** From now on each version of node [nodeIndex] owns its later messages. */
fun Conversation.markBranched(nodeIndex: Int): Conversation {
    val node = messageNodes.getOrNull(nodeIndex) ?: return this
    return if (node.branched) this else replaceNode(nodeIndex, node.copy(branched = true))
}

private fun Conversation.replaceNode(index: Int, node: MessageNode): Conversation =
    copy(messageNodes = messageNodes.toMutableList().also { it[index] = node })

/**
 * Adds [message] as the shown version of node [index] in place. On a branched node the new
 * version starts its own continuation: the later messages stay with the version they followed.
 */
internal fun MutableList<MessageNode>.addGeneratedVersion(index: Int, message: UIMessage, stashLater: Boolean = true) {
    val node = this[index]
    var stashes = node.branches
    if (stashLater && node.branched && index < lastIndex) {
        val oldId = node.currentMessage.id
        stashes = stashes - oldId + (oldId to subList(index + 1, size).toList())
        while (lastIndex > index) removeAt(lastIndex)
    }
    val grown = node.messages + message
    this[index] = node.copy(messages = grown, selectIndex = grown.lastIndex, branches = stashes)
}
