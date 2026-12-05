package me.rerere.rikkahub.data.repository

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.NodeFingerprint
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-03 perf round - [computeNodeSyncPlan] drives the diff-sync write path that
 * replaced the per-save delete-all + reinsert-all rewrite on updateConversation.
 *
 * Node identity is the node id; a node is "changed" when its index, selected variant
 * or encoded messages differ from the persisted row.
 */
class ConversationNodeSyncPlanTest {

    private fun node(text: String, selectIndex: Int = 0): MessageNode =
        MessageNode(
            messages = listOf(
                UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))
            ),
            selectIndex = selectIndex,
        )

    private fun fingerprint(node: MessageNode, index: Int): NodeFingerprint =
        NodeFingerprint(
            id = node.id.toString(),
            nodeIndex = index,
            selectIndex = node.selectIndex,
            messages = JsonInstant.encodeToString(node.messages),
        )

    private fun plan(existing: List<NodeFingerprint>, nodes: List<MessageNode>) =
        computeNodeSyncPlan("conv", existing, nodes)

    @Test
    fun `fresh conversation plans only inserts`() {
        val a = node("a")
        val b = node("b")
        val p = plan(emptyList(), listOf(a, b))
        assertEquals(listOf(a.id.toString(), b.id.toString()), p.insert.map { it.id })
        assertTrue(p.update.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
        // indexes follow the in-memory order
        assertEquals(listOf(0, 1), p.insert.map { it.nodeIndex })
    }

    @Test
    fun `unchanged nodes produce no writes`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1))
        val p = plan(existing, listOf(a, b))
        assertTrue(p.insert.isEmpty())
        assertTrue(p.update.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `grown streaming tail updates exactly the tail`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1))
        val bGrown = b.copy(
            messages = b.messages + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("more")),
            )
        )
        val p = plan(existing, listOf(a, bGrown))
        assertEquals(listOf(b.id.toString()), p.update.map { it.id })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `appended node inserts only that node`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(fingerprint(a, 0))
        val p = plan(existing, listOf(a, b))
        assertEquals(listOf(b.id.toString()), p.insert.map { it.id })
        assertEquals(1, p.insert.first().nodeIndex)
        assertTrue(p.update.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `truncation deletes the removed ids`() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1), fingerprint(c, 2))
        val p = plan(existing, listOf(a))
        assertEquals(listOf(b.id.toString(), c.id.toString()), p.deleteIds)
        assertTrue(p.insert.isEmpty())
        assertTrue(p.update.isEmpty())
    }

    @Test
    fun `reorder updates moved indexes without insert or delete`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1))
        val p = plan(existing, listOf(b, a))
        // both rows moved; updates follow the new list order
        assertEquals(listOf(b.id.toString(), a.id.toString()), p.update.map { it.id })
        assertEquals(listOf(0, 1), p.update.map { it.nodeIndex })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `branch switch updates the select index only`() {
        val a = node("a", selectIndex = 0)
        val existing = listOf(fingerprint(a, 0))
        val p = plan(existing, listOf(a.copy(selectIndex = 1)))
        assertEquals(listOf(a.id.toString()), p.update.map { it.id })
        assertEquals(1, p.update.first().selectIndex)
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `middle edit updates that node only`() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1), fingerprint(c, 2))
        val bEdited = node("b-edited").let { it.copy(id = b.id) }
        val p = plan(existing, listOf(a, bEdited, c))
        assertEquals(listOf(b.id.toString()), p.update.map { it.id })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `mixed add remove and edit`() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val d = node("d")
        val existing = listOf(fingerprint(a, 0), fingerprint(b, 1), fingerprint(c, 2))
        val cEdited = c.copy(
            messages = c.messages + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("edit")),
            )
        )
        val p = plan(existing, listOf(a, cEdited, d))
        assertEquals(listOf(b.id.toString()), p.deleteIds)
        assertEquals(listOf(c.id.toString()), p.update.map { it.id })
        assertEquals(listOf(d.id.toString()), p.insert.map { it.id })
        assertEquals(2, p.insert.first().nodeIndex)
    }

    @Test
    fun `insert entities carry the conversation id and encoded messages`() {
        val a = node("hello")
        val p = computeNodeSyncPlan("conv-42", emptyList(), listOf(a))
        val entity = p.insert.single()
        assertEquals("conv-42", entity.conversationId)
        assertEquals(JsonInstant.encodeToString(a.messages), entity.messages)
        assertEquals(a.id.toString(), entity.id)
    }

    // ---- improve-10 M02 - encode-skip cache ----

    @Test
    fun `an unchanged node instance skips re-encoding and reuses its cache entry`() {
        val a = node("a")
        val first = computeNodeSyncPlan("conv", emptyList(), listOf(a))
        // Second sync: same in-memory instance, DB row exactly as we wrote it.
        val db = listOf(NodeFingerprint(a.id.toString(), 0, 0, first.insert.single().messages))
        val second = computeNodeSyncPlan("conv", db, listOf(a), first.nextCache)
        assertTrue("no writes", second.insert.isEmpty() && second.update.isEmpty())
        assertSame(
            "skip branch reused the cached entry",
            first.nextCache[a.id.toString()], second.nextCache[a.id.toString()],
        )
    }

    @Test
    fun `a grown tail is encoded and updated - its cache entry is rebuilt`() {
        val a = node("a")
        val first = computeNodeSyncPlan("conv", emptyList(), listOf(a))
        val db = listOf(NodeFingerprint(a.id.toString(), 0, 0, first.insert.single().messages))
        val grown = a.copy(
            messages = a.messages + UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text("more")),
            )
        )
        val p = computeNodeSyncPlan("conv", db, listOf(grown), first.nextCache)
        assertEquals(1, p.update.size)
        assertNotSame(first.nextCache[a.id.toString()], p.nextCache[a.id.toString()])
    }

    @Test
    fun `an external row edit defeats the cache - the node is re-encoded and updated`() {
        val a = node("a")
        val first = computeNodeSyncPlan("conv", emptyList(), listOf(a))
        // Same in-memory instance, but the DB row was changed by someone else.
        val db = listOf(NodeFingerprint(a.id.toString(), 0, 0, "{\"tampered\":true}"))
        val p = computeNodeSyncPlan("conv", db, listOf(a), first.nextCache)
        assertEquals(1, p.update.size)
        assertNotSame(first.nextCache[a.id.toString()], p.nextCache[a.id.toString()])
    }

    // ---- deep-20 C32 (L19): identity fast path + on-demand content ----

    private fun identityFingerprint(node: MessageNode, index: Int): NodeFingerprint =
        NodeFingerprint(id = node.id.toString(), nodeIndex = index, selectIndex = node.selectIndex)

    /** Cache entry as [ConversationRepository] would hold after a prior sync. */
    private fun cacheFor(vararg nodes: MessageNode): Map<String, SyncedNode> =
        nodes.mapIndexed { index, node ->
            node.id.toString() to SyncedNode(
                nodeIndex = index,
                selectIndex = node.selectIndex,
                messages = node.messages,
                encoded = JsonInstant.encodeToString(node.messages),
            )
        }.toMap()

    @Test
    fun `identity fast path skips without content when cache matches`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(identityFingerprint(a, 0), identityFingerprint(b, 1))
        val p = computeNodeSyncPlan("conv", existing, listOf(a, b), cacheFor(a, b))
        assertTrue(p.insert.isEmpty())
        assertTrue(p.update.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
        assertEquals(setOf(a.id.toString(), b.id.toString()), p.nextCache.keys)
    }

    @Test
    fun `cold cache with fetched content detects a changed row`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(identityFingerprint(a, 0), identityFingerprint(b, 1))
        // Only b's content was fetched (cache cold for both) and it differs from memory.
        val p = computeNodeSyncPlan(
            "conv",
            existing,
            listOf(a, b),
            prevEncoded = null,
            contentById = mapOf(
                a.id.toString() to JsonInstant.encodeToString(a.messages),
                b.id.toString() to JsonInstant.encodeToString(node("stale").messages),
            ),
        )
        assertEquals(listOf(b.id.toString()), p.update.map { it.id })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `identity mismatch forces an update without content`() {
        val a = node("a")
        val b = node("b")
        val existing = listOf(identityFingerprint(a, 0), identityFingerprint(b, 1))
        val cache = cacheFor(a, b)
        // b moved to index 0: identity differs -> update regardless of content.
        val p = computeNodeSyncPlan("conv", existing, listOf(b, a), cache)
        assertEquals(listOf(b.id.toString(), a.id.toString()), p.update.map { it.id })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }

    @Test
    fun `unknown content on a warm-identity row rewrites conservatively`() {
        val a = node("a")
        val existing = listOf(identityFingerprint(a, 0))
        // Cache cold AND no content fetched: identity says nothing changed but content is
        // unknown -> one redundant rewrite, never a silently stale row.
        val p = computeNodeSyncPlan("conv", existing, listOf(a), prevEncoded = null)
        assertEquals(listOf(a.id.toString()), p.update.map { it.id })
        assertTrue(p.insert.isEmpty())
        assertTrue(p.deleteIds.isEmpty())
    }
}
