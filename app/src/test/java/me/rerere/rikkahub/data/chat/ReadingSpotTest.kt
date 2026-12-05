package me.rerere.rikkahub.data.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** A chat reopens where it was left; read to the end or a deleted message means the bottom. */
class ReadingSpotTest {

    private val node = Uuid.random()

    @Test
    fun `a chat left mid-way reopens at that message and offset`() {
        val spot = ReadingSpot(nodeId = node.toString(), offset = 120, atBottom = false)
        assertEquals(4 to 120, readingSpotTarget(spot) { if (it == node) 4 else -1 })
    }

    @Test
    fun `a chat read to the end, never saved, or whose message is gone reopens at the bottom`() {
        assertNull(readingSpotTarget(ReadingSpot(nodeId = node.toString(), atBottom = true)) { 4 })
        assertNull(readingSpotTarget(null) { 4 })
        assertNull(readingSpotTarget(ReadingSpot(nodeId = node.toString(), atBottom = false)) { -1 })
        assertNull(readingSpotTarget(ReadingSpot(nodeId = "not-an-id", atBottom = false)) { 4 })
    }

    @Test
    fun `only the most recently read chats are kept`() {
        var state = ReadingSpots()
        repeat(5) { i -> state = upsertReadingSpot(state, "c$i", ReadingSpot(updatedAtMs = i.toLong()), max = 3) }
        assertEquals(setOf("c2", "c3", "c4"), state.spots.keys)
        state = upsertReadingSpot(state, "c2", ReadingSpot(updatedAtMs = 10), max = 3)
        assertTrue("c2" in state.spots)
        assertEquals(3, state.spots.size)
    }
}
