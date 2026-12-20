package me.rerere.rikkahub.data.model

import android.net.Uri
import androidx.core.net.toUri
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.InstantSerializer
import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.room.RoomMode
import java.time.Instant
import kotlin.uuid.Uuid

@Serializable
data class Conversation(
    val id: Uuid = Uuid.random(),
    val assistantId: Uuid,
    val title: String = "",
    val messageNodes: List<MessageNode>,
    val chatSuggestions: List<String> = emptyList(),
    val isPinned: Boolean = false,
    /** Incognito: local-only persistence, no fan-out (see the gates). */
    val isEphemeral: Boolean = false,
    @Serializable(with = InstantSerializer::class)
    val createAt: Instant = Instant.now(),
    @Serializable(with = InstantSerializer::class)
    val updateAt: Instant = Instant.now(),
    val customSystemPrompt: String? = null,
    // Set only by SubAgentEngine when subagent_dispatch resolves an explicit model_id.
    // Null (the default, and what every persisted conversation decodes to) means "use the
    // assistant/settings default" - see ChatService.handleMessageComplete.
    val chatModelId: Uuid? = null,
    val modeInjectionIds: Set<Uuid> = emptySet(),
    val lorebookIds: Set<Uuid> = emptySet(),
    // Absolute path inside the workspace rootfs
    val workspaceCwd: String? = null,
    // 所属文件夹（助手内分组），null 表示未归入任何文件夹
    val folderId: Uuid? = null,
    // SOTA round - per-conversation memory recall override. null = inherit the assistant's
    // enableMemory; true/false pin it for this conversation only.
    val memoryEnabled: Boolean? = null,
    // 4.3 remainder - per-conversation wallpaper override. null = inherit the assistant's
    // background; "gradient"/"none" force a mode; any other value is an image ref.
    val wallpaper: String? = null,
    // audit/rooms (P1) - group conversation membership. Empty = a normal 1:1 chat; the first
    // entry is the host when [roomHostId] is null. Order is the user's, and it is what the
    // mention parser and the participant picker both read.
    val participants: List<Uuid> = emptyList(),
    val roomMode: RoomMode = RoomMode.NONE,
    val roomHostId: Uuid? = null,
    /** A room's own settings (voices, per-room models, daily budget, today's spend). */
    val roomConfig: me.rerere.rikkahub.room.RoomConfig = me.rerere.rikkahub.room.RoomConfig(),
    @Transient
    val newConversation: Boolean = false,
    /** Sidebar rows only: a reply finished since the chat was last opened. */
    @Transient
    val unread: Boolean = false,
) {
    // Per-instance memo: conversation instances are copy()-replaced on
    // every change, so this recomputes exactly when the content could have changed, while
    // repeated reads within one snapshot (the streaming paths read .files several times
    // per update) stay O(1).
    val files: List<Uri> by lazy { fileUrls.map { it.toUri() } }

    /** The local files [files] names, as text. */
    val fileUrls: Set<String> by lazy {
        // Stashed versions count too: their files must outlive the switch away from them.
        allNodes()
            .flatMap { node -> node.messages.flatMap { it.parts } }
            .localFileUrls()
    }

    /**
     *  当前选中的 message
     *
     *  Per-instance memo, same rationale as [files]: hot paths call this
     *  repeatedly per snapshot; instances are copy()-replaced so the memo cannot go stale.
     */
    val currentMessages: List<UIMessage> by lazy {
        // A stale variant index must not crash every render path.
        // MessageNode.currentMessage already falls back; mirror that here.
        messageNodes.map { node -> node.messages.getOrNull(node.selectIndex) ?: node.messages.last() }
    }

    fun getMessageNodeByMessage(message: UIMessage): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.contains(message) }
    }

    fun getMessageNodeByMessageId(messageId: Uuid): MessageNode? {
        return messageNodes.firstOrNull { node -> node.messages.any { it.id == messageId } }
    }

    companion object {
        fun ofId(
            id: Uuid,
            assistantId: Uuid = DEFAULT_ASSISTANT_ID,
            messages: List<MessageNode> = emptyList(),
            newConversation: Boolean = false
        ) = Conversation(
            id = id,
            assistantId = assistantId,
            messageNodes = messages,
            newConversation = newConversation,
        )
    }
}

@Serializable
data class MessageNode(
    val id: Uuid = Uuid.random(),
    val messages: List<UIMessage>,
    val selectIndex: Int = 0,
    /** Each version's own later messages while another version is shown, by version id. */
    val branches: Map<Uuid, List<MessageNode>> = emptyMap(),
    /** Set once the user edits or regenerates here: from then on every version owns its later messages. */
    val branched: Boolean = false,
    @Transient
    val isFavorite: Boolean = false,
) {
    /**
     * The currently-selected variant of this node. [selectIndex] can lag behind a shrink
     * of [messages] (variant regeneration swaps the list before the index is rewritten),
     * so a stale index falls back to the newest variant instead of throwing — every caller
     * is a render path, and crashing the whole chat list over a transient index mismatch
     * is never the right failure mode. Throws only for a genuinely empty node, which is an
     * invariant violation (nodes are created with at least one message).
     */
    val currentMessage get() = messages.getOrNull(selectIndex)
        ?: messages.lastOrNull()
        ?: throw IllegalStateException("MessageNode has no messages")

    val role get() = messages.firstOrNull()?.role ?: MessageRole.USER

    companion object {
        fun of(message: UIMessage) = MessageNode(
            messages = listOf(message),
            selectIndex = 0
        )
    }
}

fun UIMessage.toMessageNode(): MessageNode {
    return MessageNode(
        messages = listOf(this),
        selectIndex = 0
    )
}

/**
 * [this] moved to the assistant [assistantId], with no message keeping the context block it was sent
 * with ([UIMessage.sentContext]), in any version. Those blocks hold the old assistant's memories,
 * notes and continuity text, and a cloud chat sends each of them again on every request, possibly
 * to another provider now; the next turn sends the new assistant's block as the chat's base instead.
 */
fun Conversation.movedToAssistant(assistantId: Uuid): Conversation =
    copy(assistantId = assistantId, messageNodes = messageNodes.map { it.withoutSentContexts() })

private fun MessageNode.withoutSentContexts(): MessageNode = copy(
    messages = messages.withoutSentContexts(),
    branches = branches.mapValues { (_, nodes) -> nodes.map { it.withoutSentContexts() } },
)

/** [this] with no message keeping the context block it was sent with ([UIMessage.sentContext]). */
internal fun List<UIMessage>.withoutSentContexts(): List<UIMessage> =
    if (none { it.sentContext != null }) this else map { if (it.sentContext == null) it else it.copy(sentContext = null) }

/** 本地附件引用，包含工具结果中的嵌套附件。 */
internal fun List<UIMessagePart>.localFileUrls(): Set<String> = buildSet {
    this@localFileUrls.forEach { part ->
        val url = when (part) {
            is UIMessagePart.Image -> part.url
            is UIMessagePart.Document -> part.url
            is UIMessagePart.Video -> part.url
            is UIMessagePart.Audio -> part.url
            is UIMessagePart.Tool -> {
                addAll(part.output.localFileUrls())
                null
            }

            else -> null
        }
        if (url?.startsWith("file://") == true) add(url)
    }
}

/**
 * Merge a pre-delete undo snapshot back onto the CURRENT live state.
 *
 * The delete-undo flow snapshots the conversation before the deletion; by the time Undo
 * runs, the live session may have changed (a send landed inside the 6 s window). This
 * merge restores every node/message the snapshot had that the current state no longer
 * carries — removed nodes re-inserted at their original index, removed messages restored
 * in their original order inside their node — while keeping everything the current state
 * gained afterwards (appended nodes/messages stay; current field edits like title are
 * preserved). Pure function; unit-tested by RestoreMergeTest.
 */
internal fun Conversation.mergeRestoredSnapshot(snapshot: Conversation): Conversation {
    if (id != snapshot.id) return this
    val snapshotById = snapshot.messageNodes.associateBy { it.id }
    val currentIds = messageNodes.map { it.id }.toHashSet()

    val rebuilt = ArrayList<MessageNode>(messageNodes.size + 1)
    messageNodes.forEach { node ->
        val snap = snapshotById[node.id]
        if (snap == null) {
            rebuilt.add(node)
        } else {
            val snapIds = snap.messages.map { it.id }.toHashSet()
            val gained = node.messages.filter { m -> m.id !in snapIds }
            val mergedMessages = snap.messages + gained
            val mergedSelect = node.selectIndex.coerceIn(0, mergedMessages.lastIndex)
            rebuilt.add(
                node.copy(
                    messages = mergedMessages,
                    selectIndex = mergedSelect,
                    // Stashed versions come back too; anything stashed since wins.
                    branches = snap.branches + node.branches,
                    branched = node.branched || snap.branched,
                )
            )
        }
    }
    // Re-insert nodes the delete dropped, in snapshot order, at their original index.
    snapshot.messageNodes.forEachIndexed { index, snapNode ->
        if (snapNode.id !in currentIds) {
            rebuilt.add(index.coerceAtMost(rebuilt.size), snapNode)
        }
    }
    return copy(messageNodes = rebuilt)
}

