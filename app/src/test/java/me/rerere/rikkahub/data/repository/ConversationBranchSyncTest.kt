package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.dao.NodeFingerprint
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.addVariant
import me.rerere.rikkahub.data.model.switchVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Saving a chat keeps the later messages of every version, not only the ones on screen. */
class ConversationBranchSyncTest {

    private fun saved(plan: NodeSyncPlan): List<NodeFingerprint> =
        (plan.insert + plan.update).map {
            NodeFingerprint(it.id, it.nodeIndex, it.selectIndex, it.messages, it.branchOwner, it.branched)
        }

    @Test
    fun `an edit saves the old later messages as rows of the old version, deleting none`() {
        val q = UIMessage.user("q")
        val chat = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(q), MessageNode.of(UIMessage.assistant("a")), MessageNode.of(UIMessage.user("later"))),
        )
        val first = computeNodeSyncPlan("c", emptyList(), chat.messageNodes)
        val edited = chat.addVariant(0, UIMessage.user("q2"))

        val plan = computeNodeSyncPlan("c", saved(first), edited.messageNodes, first.nextCache)

        assertTrue(plan.deleteIds.isEmpty())
        val stashed = plan.update.filter { it.branchOwner != null }
        assertEquals(setOf(q.id.toString()), stashed.map { it.branchOwner }.toSet())
        assertEquals(listOf(0, 1), stashed.map { it.nodeIndex })
        assertTrue(plan.update.single { it.branchOwner == null }.branched)
    }

    @Test
    fun `switching back moves the rows to the shown chat and stashes the other version's`() {
        val q = UIMessage.user("q")
        val chat = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(MessageNode.of(q), MessageNode.of(UIMessage.assistant("a"))),
        )
        val edited = chat.addVariant(0, UIMessage.user("q2")).let {
            it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.assistant("a2")))
        }
        val first = computeNodeSyncPlan("c", emptyList(), edited.messageNodes)
        val back = edited.switchVariant(0, 0)

        val plan = computeNodeSyncPlan("c", saved(first), back.messageNodes, first.nextCache)

        assertTrue(plan.deleteIds.isEmpty())
        assertTrue(plan.insert.isEmpty())
        val owners = plan.update.associate { it.id to it.branchOwner }
        assertEquals(null, owners[chat.messageNodes[1].id.toString()])
        assertEquals(edited.messageNodes[0].messages[1].id.toString(), owners[edited.messageNodes[1].id.toString()])
    }
}
