package me.rerere.rikkahub.web.routes

import kotlin.time.Duration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import me.rerere.rikkahub.web.dto.ConversationDto
import me.rerere.rikkahub.web.dto.MessageNodeDto

internal data class NodeDiff(
    val nodeIndex: Int,
    val node: MessageNodeDto
)

/**
 * The node updates that turn this conversation into [current], one per node that changed in place
 * or was added at the end (several at once while crew members stream side by side); empty when no
 * node changed and only the generating state or the update time moved, which a node update carries
 * too. Null when only a whole snapshot can say it: the chat's own fields changed, a node went, or
 * another node took a node's place.
 */
internal fun ConversationDto.nodeDiffsOrNull(current: ConversationDto): List<NodeDiff>? {
    if (id != current.id || assistantId != current.assistantId || createAt != current.createAt) {
        return null
    }

    if (
        title != current.title ||
        chatSuggestions != current.chatSuggestions ||
        isPinned != current.isPinned ||
        customSystemPrompt != current.customSystemPrompt ||
        modeInjectionIds != current.modeInjectionIds ||
        lorebookIds != current.lorebookIds ||
        workspaceCwd != current.workspaceCwd ||
        folderId != current.folderId ||
        // A node update carries only the node: a change to the chat's own fields needs the snapshot.
        chatModelId != current.chatModelId ||
        memoryEnabled != current.memoryEnabled ||
        queue != current.queue
    ) {
        return null
    }

    // Every other field a node update does not carry needs the snapshot too: the crew's (who is in
    // the chat, its mode and lead, and the crew summary with its task board) and any added later.
    // Compared by value, so the crew rebuilt for every streamed chunk counts only when it really
    // changed (a member, the task's progress, the day's spend), never once per chunk.
    if (copy(messages = current.messages, updateAt = current.updateAt, isGenerating = current.isGenerating) != current) {
        return null
    }

    if (messages.size > current.messages.size) {
        return null
    }

    val diffs = ArrayList<NodeDiff>()
    for (index in current.messages.indices) {
        val previousNode = messages.getOrNull(index)
        val currentNode = current.messages[index]
        if (previousNode == currentNode) continue
        // A different node in this place (one deleted, another added): the browser would put the
        // update on the wrong node.
        if (previousNode != null && previousNode.id != currentNode.id) return null
        diffs += NodeDiff(nodeIndex = index, node = currentNode)
    }
    return diffs
}

/**
 * At most one value per [period]: the first at once, then the newest one after each pause. Values
 * in between are skipped, the last one never is (a stream's final state always arrives).
 */
internal fun <T> Flow<T>.throttleLatest(period: Duration): Flow<T> = conflate().transform { value ->
    emit(value)
    delay(period)
}
