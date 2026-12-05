package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * dig 03 F1/F13 - the boot backfill window helper: only rows inside the semantic-search
 * window are embedded; missing times (legacy/repair) are skipped instead of embedded blind.
 */
class BackfillWindowTest {

    private val day = 86_400_000L
    private val now = 1_700_000_000_000L
    private val cutoff = now - 90 * day

    @Test
    fun `in-window rows are embedded`() {
        assertTrue(withinBackfillWindow(now, cutoff))
        assertTrue(withinBackfillWindow(cutoff, cutoff))
        assertTrue(withinBackfillWindow(cutoff + 1, cutoff))
    }

    @Test
    fun `out-of-window rows are skipped`() {
        assertFalse(withinBackfillWindow(cutoff - 1, cutoff))
        assertFalse(withinBackfillWindow(cutoff - 200 * day, cutoff))
    }

    @Test
    fun `missing time is skipped rather than embedded blind`() {
        assertFalse(withinBackfillWindow(null, cutoff))
    }

    @Test
    fun `stale ids are the cached rows the conversation no longer contains`() {
        // dig 03 F24 - the prune delta: only ids absent from the keep set are deleted.
        val existing = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "d"), staleEmbeddingIds(existing, setOf("a", "c")))
        assertEquals(emptyList<String>(), staleEmbeddingIds(existing, existing.toSet()))
        assertEquals(existing, staleEmbeddingIds(existing, emptySet()))
    }
}
