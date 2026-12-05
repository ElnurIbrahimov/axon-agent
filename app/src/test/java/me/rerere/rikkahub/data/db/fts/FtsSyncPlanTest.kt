package me.rerere.rikkahub.data.db.fts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-03 perf round - [computeFtsSyncPlan] drives the incremental message_fts write
 * path that replaced the per-save DELETE-all + INSERT-all rewrite of a conversation.
 */
class FtsSyncPlanTest {

    private fun row(id: String, text: String) = FtsRow(messageId = id, nodeId = "node-$id", text = text)

    @Test
    fun `unchanged rows produce no ops`() {
        val existing = mapOf("m1" to "alpha", "m2" to "beta")
        val incoming = mapOf("m1" to row("m1", "alpha"), "m2" to row("m2", "beta"))
        val plan = computeFtsSyncPlan(existing, incoming)
        assertTrue(plan.deleteMessageIds.isEmpty())
        assertTrue(plan.insertRows.isEmpty())
    }

    @Test
    fun `new message inserts only itself`() {
        val existing = mapOf("m1" to "alpha")
        val incoming = mapOf("m1" to row("m1", "alpha"), "m2" to row("m2", "beta"))
        val plan = computeFtsSyncPlan(existing, incoming)
        assertEquals(listOf("m2"), plan.insertRows.map { it.messageId })
        assertTrue(plan.deleteMessageIds.isEmpty())
    }

    @Test
    fun `edited text reinserts the edited message`() {
        val existing = mapOf("m1" to "alpha", "m2" to "old text")
        val incoming = mapOf("m1" to row("m1", "alpha"), "m2" to row("m2", "new text"))
        val plan = computeFtsSyncPlan(existing, incoming)
        assertEquals(listOf("m2"), plan.insertRows.map { it.messageId })
        assertTrue(plan.deleteMessageIds.isEmpty())
    }

    @Test
    fun `removed message deletes only itself`() {
        val existing = mapOf("m1" to "alpha", "m2" to "beta")
        val incoming = mapOf("m1" to row("m1", "alpha"))
        val plan = computeFtsSyncPlan(existing, incoming)
        assertEquals(listOf("m2"), plan.deleteMessageIds)
        assertTrue(plan.insertRows.isEmpty())
    }

    @Test
    fun `message that became blank is deleted (it no longer appears in incoming)`() {
        val existing = mapOf("m1" to "alpha", "m2" to "was text")
        // callers only put non-blank texts into incoming
        val incoming = mapOf("m1" to row("m1", "alpha"))
        val plan = computeFtsSyncPlan(existing, incoming)
        assertEquals(listOf("m2"), plan.deleteMessageIds)
    }

    @Test
    fun `mixed add edit and remove`() {
        val existing = mapOf("m1" to "keep", "m2" to "edit me", "m3" to "remove me")
        val incoming = mapOf(
            "m1" to row("m1", "keep"),
            "m2" to row("m2", "edited"),
            "m4" to row("m4", "added"),
        )
        val plan = computeFtsSyncPlan(existing, incoming)
        assertEquals(listOf("m3"), plan.deleteMessageIds)
        assertEquals(listOf("m2", "m4"), plan.insertRows.map { it.messageId })
    }

    @Test
    fun `first index of a conversation inserts everything`() {
        val incoming = mapOf("m1" to row("m1", "a"), "m2" to row("m2", "b"))
        val plan = computeFtsSyncPlan(emptyMap(), incoming)
        assertEquals(listOf("m1", "m2"), plan.insertRows.map { it.messageId })
        assertTrue(plan.deleteMessageIds.isEmpty())
    }

    @Test
    fun `row payload carries node id and text for the rebuild`() {
        val incoming = mapOf("m9" to FtsRow(messageId = "m9", nodeId = "n9", text = "payload"))
        val plan = computeFtsSyncPlan(emptyMap(), incoming)
        val row = plan.insertRows.single()
        assertEquals("n9", row.nodeId)
        assertEquals("payload", row.text)
    }
}
