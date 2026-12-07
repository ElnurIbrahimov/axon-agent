package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.ContextCompactionView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** Every version of a message keeps its own later messages once the user edits or regenerates there. */
class ConversationBranchesTest {

    private fun chat(vararg nodes: MessageNode) =
        Conversation.ofId(Uuid.random()).copy(messageNodes = nodes.toList())

    private fun Conversation.texts(): List<String> = currentMessages.map { it.toText() }

    private fun node(vararg variants: UIMessage, select: Int = 0) =
        MessageNode(messages = variants.toList(), selectIndex = select)

    @Test
    fun `an edit keeps the old later messages with the old wording`() {
        val q1 = UIMessage.user("first question")
        val a1 = UIMessage.assistant("first answer")
        val q2 = UIMessage.user("second question")
        val a2 = UIMessage.assistant("second answer")
        val start = chat(MessageNode.of(q1), MessageNode.of(a1), MessageNode.of(q2), MessageNode.of(a2))

        val edited = start.addVariant(0, UIMessage.user("first question, reworded"))

        assertEquals(listOf("first question, reworded"), edited.texts())
        val back = edited.switchVariant(0, 0)
        assertEquals(listOf("first question", "first answer", "second question", "second answer"), back.texts())
    }

    @Test
    fun `switching away and back keeps each version's own continuation`() {
        val q = UIMessage.user("q")
        val start = chat(MessageNode.of(q), MessageNode.of(UIMessage.assistant("old answer")))
        val edited = start.addVariant(0, UIMessage.user("q2"))
            .let { it.copy(messageNodes = it.messageNodes + MessageNode.of(UIMessage.assistant("new answer"))) }

        val old = edited.switchVariant(0, 0)
        assertEquals(listOf("q", "old answer"), old.texts())
        val again = old.switchVariant(0, 1)
        assertEquals(listOf("q2", "new answer"), again.texts())
    }

    @Test
    fun `a node never branched shares its later messages between versions`() {
        val start = chat(
            node(UIMessage.assistant("reply"), UIMessage.assistant("corrected reply"), select = 1),
            MessageNode.of(UIMessage.user("follow-up")),
        )
        val switched = start.switchVariant(0, 0)
        assertEquals(listOf("reply", "follow-up"), switched.texts())
    }

    @Test
    fun `a new version written by generation stashes the later messages of a branched node`() {
        val q = UIMessage.user("q")
        val oldAnswer = UIMessage.assistant("old answer")
        val start = chat(MessageNode.of(q), MessageNode.of(oldAnswer), MessageNode.of(UIMessage.user("later")))
            .markBranched(1)

        val regenerated = ContextCompactionView.mergeGeneratedMessages(
            start, listOf(q, UIMessage.assistant("new answer")), inputSize = 1, versionOfNodeId = start.messageNodes[1].id,
        )

        assertEquals(listOf("q", "new answer"), regenerated.texts())
        assertEquals(listOf("q", "old answer", "later"), regenerated.switchVariant(1, 0).texts())
    }

    @Test
    fun `generation on a node never branched keeps the shared later messages as before`() {
        val q = UIMessage.user("q")
        val start = chat(MessageNode.of(q), MessageNode.of(UIMessage.assistant("old")), MessageNode.of(UIMessage.user("later")))
        val regenerated = ContextCompactionView.mergeGeneratedMessages(
            start, listOf(q, UIMessage.assistant("new")), inputSize = 1, versionOfNodeId = start.messageNodes[1].id,
        )
        assertEquals(listOf("q", "new", "later"), regenerated.texts())
    }

    @Test
    fun `stashes nest and survive a flatten and rebuild`() {
        val q = UIMessage.user("q")
        val start = chat(
            MessageNode.of(q),
            MessageNode.of(UIMessage.assistant("a")),
            MessageNode.of(UIMessage.user("q-later")),
            MessageNode.of(UIMessage.assistant("a-later")),
        )
        val inner = start.addVariant(2, UIMessage.user("q-later edited"))
        val outer = inner.addVariant(0, UIMessage.user("q edited"))

        val rebuilt = rebuildBranches(outer.messageNodes.flattenBranches())

        assertEquals(outer.messageNodes, rebuilt)
        val restored = outer.copy(messageNodes = rebuilt).switchVariant(0, 0)
        assertEquals(listOf("q", "a", "q-later edited"), restored.texts())
        assertEquals(listOf("q", "a", "q-later", "a-later"), restored.switchVariant(2, 0).texts())
    }

    @Test
    fun `stored rows place live nodes first with no owner and stashes under their version`() {
        val q = UIMessage.user("q")
        val edited = chat(MessageNode.of(q), MessageNode.of(UIMessage.assistant("a")))
            .addVariant(0, UIMessage.user("q2"))
        val rows = edited.messageNodes.flattenBranches()
        assertEquals(listOf(null, q.id), rows.map { it.owner })
        assertEquals(listOf(0, 0), rows.map { it.index })
        assertTrue(rows.all { it.node.branches.isEmpty() })
    }

    @Test
    fun `files count attachments in stashed versions`() {
        val q = UIMessage.user("q")
        val withFile = UIMessage.assistant("see file").copy(
            parts = listOf(me.rerere.ai.ui.UIMessagePart.Image(url = "file:///data/chat/pic.png")),
        )
        val edited = chat(MessageNode.of(q), MessageNode.of(withFile)).addVariant(0, UIMessage.user("q2"))
        assertEquals(setOf("file:///data/chat/pic.png"), edited.fileUrls)
    }

    @Test
    fun `undo merge keeps stashed versions`() {
        val q = UIMessage.user("q")
        val snapshot = chat(MessageNode.of(q), MessageNode.of(UIMessage.assistant("a")))
            .addVariant(0, UIMessage.user("q2"))
        val afterDelete = snapshot.copy(messageNodes = snapshot.messageNodes.map { it.copy(branches = emptyMap()) })
        val merged = afterDelete.mergeRestoredSnapshot(snapshot)
        assertEquals(listOf("q", "a"), merged.switchVariant(0, 0).texts())
    }

    @Test
    fun `a room's new version keeps the rest of the round in view, even on a node once branched`() {
        val q = UIMessage.user("q")
        val start = chat(MessageNode.of(q), MessageNode.of(UIMessage.assistant("old")), MessageNode.of(UIMessage.assistant("peer")))
            .markBranched(1)
            .copy(roomMode = me.rerere.rikkahub.room.RoomMode.MENTION)
        val regenerated = ContextCompactionView.mergeGeneratedMessages(
            start, listOf(q, UIMessage.assistant("new")), inputSize = 1, versionOfNodeId = start.messageNodes[1].id,
        )
        assertEquals(listOf("q", "new", "peer"), regenerated.texts())
    }
}
