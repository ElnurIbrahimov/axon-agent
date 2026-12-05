package me.rerere.rikkahub.service.chat

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-23 4.3 - a regeneration re-enters the post-turn extraction for the same user turn.
 * The repository's dedupe is exact-normalized plus a 0.85 lexical overlap, so a REWORDED retry does
 * not match what the previous attempt stored: the turn becomes two near-identical memories.
 *
 * The guard is keyed on the USER turn, because the assistant reply is exactly what differs between
 * attempts. It is a small access-ordered LRU, so a long-lived process does not keep one entry per
 * conversation forever.
 */
class ExtractionIdempotencyTest {

    @Test
    fun `the same user turn is not extracted twice`() {
        val guard = ExtractionTurnGuard()
        assertFalse("first attempt must run", guard.alreadyExtracted("conv", "msg-1"))
        assertTrue("a regenerate of the same turn must be skipped", guard.alreadyExtracted("conv", "msg-1"))
    }

    @Test
    fun `a new user turn is extracted`() {
        val guard = ExtractionTurnGuard()
        guard.alreadyExtracted("conv", "msg-1")
        assertFalse("a new user message is a new turn", guard.alreadyExtracted("conv", "msg-2"))
    }

    @Test
    fun `conversations are tracked independently`() {
        val guard = ExtractionTurnGuard()
        guard.alreadyExtracted("conv-a", "msg-1")
        assertFalse(
            "another conversation's identical id must not suppress this one",
            guard.alreadyExtracted("conv-b", "msg-1"),
        )
    }

    @Test
    fun `the guard is bounded`() {
        val guard = ExtractionTurnGuard(capacity = 3)
        repeat(10) { i -> guard.alreadyExtracted("conv-$i", "msg") }
        assertEquals("the LRU must not grow without bound", 3, guard.size())
    }

    @Test
    fun `an evicted conversation is simply extracted again`() {
        val guard = ExtractionTurnGuard(capacity = 2)
        guard.alreadyExtracted("conv-a", "msg-1")
        guard.alreadyExtracted("conv-b", "msg-2")
        guard.alreadyExtracted("conv-c", "msg-3") // evicts conv-a
        assertFalse(
            "eviction may cost one extra extraction, never a lost fact",
            guard.alreadyExtracted("conv-a", "msg-1"),
        )
    }

    @Test
    fun `the merged extraction runs once for a user turn`() {
        // Memories and commitments both on (commitments default on) is the normal path.
        val guard = ExtractionTurnGuard()
        assertEquals(TurnExtraction.BOTH, guard.pending("conv", "msg-1", memories = true, commitments = true))
        assertEquals(
            "a retry of the same turn extracts nothing",
            TurnExtraction.NONE,
            guard.pending("conv", "msg-1", memories = true, commitments = true),
        )
        assertEquals(TurnExtraction.BOTH, guard.pending("conv", "msg-2", memories = true, commitments = true))
    }

    @Test
    fun `the commitment-only path is guarded too`() {
        val guard = ExtractionTurnGuard()
        assertEquals(TurnExtraction.COMMITMENTS, guard.pending("conv", "msg-1", memories = false, commitments = true))
        assertEquals(TurnExtraction.NONE, guard.pending("conv", "msg-1", memories = false, commitments = true))
    }

    @Test
    fun `memory-only and commitment-only do not block each other`() {
        val guard = ExtractionTurnGuard()
        assertEquals(TurnExtraction.MEMORIES, guard.pending("conv", "msg-1", memories = true, commitments = false))
        assertEquals(
            "switching the ledger on before a retry still gets the turn's commitments, not its memories again",
            TurnExtraction.COMMITMENTS,
            guard.pending("conv", "msg-1", memories = true, commitments = true),
        )
        assertEquals(TurnExtraction.NONE, guard.pending("conv", "msg-1", memories = true, commitments = true))
    }

    @Test
    fun `a turn without an id is never held back`() {
        val guard = ExtractionTurnGuard()
        assertEquals(TurnExtraction.BOTH, guard.pending("conv", null, memories = true, commitments = true))
        assertEquals(TurnExtraction.BOTH, guard.pending("conv", null, memories = true, commitments = true))
        assertEquals(TurnExtraction.NONE, guard.pending("conv", null, memories = false, commitments = false))
    }

    @Test
    fun `the extraction for a message that was edited, or replaced by a regenerate, applies nothing`() {
        val mine = UIMessage.user("my blood type is A+")
        val read = listOf(UIMessage.user("hi"), UIMessage.assistant("hello"), mine, UIMessage.assistant("Noted."))

        // Nothing changed, or the chat simply went on: the ops apply.
        assertTrue(extractionTurnStillCurrent(read, read))
        assertTrue(extractionTurnStillCurrent(read, read + UIMessage.user("thanks") + UIMessage.assistant("sure")))
        // He edited it: the edit is a new variant with a new id.
        val edited = read.take(2) + UIMessage.user("my blood type is B+") + UIMessage.assistant("Noted, B+.")
        assertFalse(extractionTurnStillCurrent(read, edited))
        // A room's regenerate at his message copies it under a new id.
        val regenerated = read.take(2) + mine.copy(id = kotlin.uuid.Uuid.random()) + UIMessage.assistant("Again.")
        assertFalse(extractionTurnStillCurrent(read, regenerated))
        // Nothing of his was read: nothing to check.
        assertTrue(extractionTurnStillCurrent(emptyList(), edited))
    }

    @Test
    fun `a dropped or not yet loaded session still applies the extraction`() {
        // Telegram /new drops the session within the extraction's few seconds; the chat flow then
        // reads a fresh session with no messages. /new resets the chat, it does not take back his words.
        val read = listOf(UIMessage.user("I moved to Berlin"), UIMessage.assistant("Noted."))
        assertTrue(extractionTurnStillCurrent(read, emptyList()))
    }
}
