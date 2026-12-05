package me.rerere.ai.agent.ports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.1 stage 1b - the agent ports carry plain DTOs. These tests pin the
 * value semantics the loop relies on (snapshot identity for dedup, prompt-block defaults),
 * and they are also the `:ai` coverage for the port package after the module move.
 */
class AgentPortsTest {

    @Test
    fun `memory snapshot defaults are loop-safe`() {
        val snapshot = MemorySnapshot(id = 7, content = "likes tea")
        assertEquals(7, snapshot.id)
        assertEquals("likes tea", snapshot.content)
        assertEquals(false, snapshot.pinned)
        assertEquals(null, snapshot.createdAt)
        assertEquals(null, snapshot.updatedAt)
    }

    @Test
    fun `memory snapshots compare by value so dedup works`() {
        val a = MemorySnapshot(id = 1, content = "x", pinned = true)
        val b = a.copy()
        val c = a.copy(content = "y")
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun `memory prompt block defaults to empty and copies`() {
        val empty = MemoryPromptBlock()
        assertEquals("", empty.text)
        assertTrue(empty.usedIds.isEmpty())

        val filled = MemoryPromptBlock(text = "block", usedIds = listOf(1, 2))
        assertEquals("block", filled.text)
        assertEquals(listOf(1, 2), filled.usedIds)
        assertEquals(filled, filled.copy())
    }
}
