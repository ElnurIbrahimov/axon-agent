package me.rerere.rikkahub.data.model

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * deep-20 C03 - undo-restore merge semantics. The delete-undo flow restores a pre-delete
 * snapshot onto the live session; these tests pin the merge rules (removed nodes/messages
 * come back at their original positions; anything the session gained in the 6 s window
 * survives; unrelated field edits are preserved).
 */
class RestoreMergeTest {

    private fun msg(role: MessageRole): UIMessage =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text("x")))

    @Test
    fun `single-message node deleted is re-inserted at its original index`() {
        val m1 = msg(MessageRole.USER)
        val m2 = msg(MessageRole.ASSISTANT)
        val m3 = msg(MessageRole.USER)
        val snapshot = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(m1), MessageNode.of(m2), MessageNode.of(m3)),
        )
        // delete node 2 (m2) the way buildConversationAfterMessageDelete does
        val current = snapshot.copy(
            messageNodes = listOf(snapshot.messageNodes[0], snapshot.messageNodes[2]),
        )
        val merged = current.mergeRestoredSnapshot(snapshot)
        assertEquals(
            listOf(m1.id, m2.id, m3.id),
            merged.messageNodes.flatMap { it.messages.map { m -> m.id } },
        )
    }

    @Test
    fun `message removed from a multi-message node is restored in original order`() {
        val a = msg(MessageRole.ASSISTANT)
        val b = msg(MessageRole.ASSISTANT)
        val node = MessageNode(messages = listOf(a, b), selectIndex = 1)
        val snapshot = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(node))
        val current = snapshot.copy(
            messageNodes = listOf(node.copy(messages = listOf(b), selectIndex = 0)),
        )
        val merged = current.mergeRestoredSnapshot(snapshot)
        assertEquals(listOf(a.id, b.id), merged.messageNodes.single().messages.map { it.id })
    }

    @Test
    fun `post-snapshot additions on a shared node are appended after the restored messages`() {
        val orig = msg(MessageRole.USER)
        val gained = msg(MessageRole.ASSISTANT)
        val snapNode = MessageNode(messages = listOf(orig), selectIndex = 0)
        val snapshot = Conversation.ofId(Uuid.random()).copy(messageNodes = listOf(snapNode))
        val current = snapshot.copy(
            messageNodes = listOf(snapNode.copy(messages = listOf(gained), selectIndex = 0)),
        )
        val merged = current.mergeRestoredSnapshot(snapshot)
        assertEquals(listOf(orig.id, gained.id), merged.messageNodes.single().messages.map { it.id })
    }

    @Test
    fun `interleaved new node inside the undo window survives`() {
        val oldMsg = msg(MessageRole.USER)
        val snapshot = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(oldMsg)),
        )
        // user deleted the only node, then sent a fresh message before tapping Undo
        val fresh = msg(MessageRole.USER)
        val current = snapshot.copy(messageNodes = listOf(MessageNode.of(fresh)))
        val merged = current.mergeRestoredSnapshot(snapshot)
        assertEquals(
            listOf(oldMsg.id, fresh.id),
            merged.messageNodes.flatMap { it.messages.map { m -> m.id } },
        )
    }

    @Test
    fun `unrelated current edits are preserved`() {
        val m = msg(MessageRole.USER)
        val snapshot = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(m)),
            title = "old",
        )
        val current = snapshot.copy(messageNodes = emptyList(), title = "new")
        val merged = current.mergeRestoredSnapshot(snapshot)
        assertEquals("new", merged.title)
        assertEquals(1, merged.messageNodes.size)
        assertEquals(m.id, merged.messageNodes.single().messages.single().id)
    }

    @Test
    fun `mismatched ids are returned unchanged`() {
        val a = Conversation.ofId(Uuid.random())
        val b = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(msg(MessageRole.USER))),
        )
        assertEquals(a, a.mergeRestoredSnapshot(b))
    }
}
