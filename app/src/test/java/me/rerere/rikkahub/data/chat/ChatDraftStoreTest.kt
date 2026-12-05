package me.rerere.rikkahub.data.chat

import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Draft round - pure state coverage for the composer draft store: blank removes,
 * upsert refreshes the timestamp, pruning keeps the newest, and the JSON shape
 * tolerates empty/legacy payloads.
 */
class ChatDraftStoreTest {

    @Test
    fun `upsert stores text and refreshes the timestamp`() {
        var state = DraftsState()
        state = upsertDraft(state, "c1", "hello", 1_000L)
        assertEquals("hello", state.drafts["c1"]?.text)
        assertEquals(1_000L, state.drafts["c1"]?.updatedAtMs)

        state = upsertDraft(state, "c1", "hello there", 2_000L)
        assertEquals("hello there", state.drafts["c1"]?.text)
        assertEquals(2_000L, state.drafts["c1"]?.updatedAtMs)
    }

    @Test
    fun `blank text removes the draft`() {
        var state = upsertDraft(DraftsState(), "c1", "hello", 1_000L)
        state = upsertDraft(state, "c1", "   ", 2_000L)
        assertNull(state.drafts["c1"])
    }

    @Test
    fun `prune keeps the newest entries only`() {
        var state = DraftsState()
        for (i in 1..5) state = upsertDraft(state, "c$i", "text $i", i.toLong() * 1_000)

        val pruned = pruneDrafts(state, max = 3)

        assertEquals(3, pruned.drafts.size)
        assertEquals(setOf("c3", "c4", "c5"), pruned.drafts.keys)
    }

    @Test
    fun `prune leaves small states untouched`() {
        val state = upsertDraft(DraftsState(), "c1", "x", 1L)
        assertEquals(state, pruneDrafts(state, max = 100))
    }

    @Test
    fun `json round-trips and empty payloads decode safely`() {
        val roundtrip = DraftsState(drafts = mapOf("c1" to DraftEntry("hi", 5L)))
        val decoded = JsonInstant.decodeFromString(
            DraftsState.serializer(),
            JsonInstant.encodeToString(DraftsState.serializer(), roundtrip),
        )
        assertEquals("hi", decoded.drafts["c1"]?.text)

        val empty = JsonInstant.decodeFromString(DraftsState.serializer(), "{}")
        assertTrue(empty.drafts.isEmpty())
    }
}
