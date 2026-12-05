package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.memory.embeddingKeepIds
import me.rerere.rikkahub.data.db.fts.ftsRowsOf
import me.rerere.rikkahub.service.chat.conversationAfterMessageDelete
import me.rerere.rikkahub.service.chat.forkedNodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Search, the memory index, fork and delete see a chat's stashed versions the right way. */
class BranchReadersTest {

    private val q = UIMessage.user("old question")
    private val a = UIMessage.assistant("old answer")
    private val edited = Conversation.ofId(Uuid.random())
        .copy(messageNodes = listOf(MessageNode.of(q), MessageNode.of(a)))
        .addVariant(0, UIMessage.user("new question"))

    @Test
    fun `search keeps the messages of a version that is not shown`() {
        assertTrue(a.id.toString() in ftsRowsOf(edited).keys)
    }

    @Test
    fun `the memory index keeps the messages of a version that is not shown`() {
        assertTrue(a.id.toString() in embeddingKeepIds(edited))
    }

    @Test
    fun `a fork copies the chat as shown with fresh ids and no stashed versions`() {
        val forked = forkedNodes(edited.switchVariant(0, 0).messageNodes, 1) { it }
        assertEquals(listOf("old question", "old answer"), forked.map { it.currentMessage.toText() })
        assertTrue(forked.all { it.branches.isEmpty() && !it.branched })
        assertTrue(forked.none { node -> edited.allNodes().any { it.id == node.id } })
    }

    @Test
    fun `deleting a version that is not shown deletes its later messages too`() {
        val after = conversationAfterMessageDelete(edited, q.id)!!
        assertTrue(after.allNodes().none { node -> node.messages.any { it.id == a.id } })
    }

    @Test
    fun `deleting the shown version shows the other with its own later messages`() {
        val newId = edited.messageNodes[0].currentMessage.id
        val after = conversationAfterMessageDelete(edited, newId)!!
        assertEquals(listOf("old question", "old answer"), after.currentMessages.map { it.toText() })
    }
}
