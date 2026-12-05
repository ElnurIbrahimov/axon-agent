package me.rerere.rikkahub.data.telegram

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The poll loop used to dispatch a batch and save the offset afterwards, so a kill or a stall
 * recycle in between delivered the same updates again, with no dedupe. The offset is now saved
 * before anything is dispatched, and a repeated update id is skipped: at most once.
 */
class TelegramOffsetTest {

    private fun update(id: Long): JsonObject = buildJsonObject { put("update_id", id) }

    @Test
    fun `the next offset is one past the highest update id`() {
        assertEquals(106L, nextOffset(100L, listOf(101L, 105L, 103L)))
        assertEquals("a cold start moves past the first batch", 8L, nextOffset(0L, listOf(7L)))
    }

    @Test
    fun `no updates, or only older ones, leave the offset alone`() {
        assertEquals(100L, nextOffset(100L, emptyList()))
        assertEquals(100L, nextOffset(100L, listOf(42L)))
    }

    @Test
    fun `a repeated update id is seen once`() {
        val seen = RecentUpdateIds(256)
        assertTrue(seen.add(5L))
        assertFalse(seen.add(5L))
        assertTrue(seen.add(6L))
    }

    @Test
    fun `only the newest ids are remembered`() {
        val seen = RecentUpdateIds(3)
        listOf(1L, 2L, 3L, 4L).forEach { seen.add(it) }
        assertFalse(seen.add(4L))
        assertTrue("the oldest id fell out", seen.add(1L))
        seen.clear()
        assertTrue("a new bot token forgets the old ids", seen.add(4L))
    }

    @Test
    fun `the offset is saved before the batch is handed out, and repeats are dropped`() = runBlocking {
        val seen = RecentUpdateIds(256)
        val events = mutableListOf<String>()
        val first = takeNewUpdates(100L, listOf(update(100L), update(101L)), seen) { events += "saved $it" }
        events += "dispatch ${first.second.size}"
        assertEquals(102L, first.first)
        assertEquals(listOf("saved 102", "dispatch 2"), events)

        // A stall recycle re-reads an older offset and Telegram sends 101 again, with 102.
        val second = takeNewUpdates(101L, listOf(update(101L), update(102L)), seen) { events += "saved $it" }
        assertEquals(103L, second.first)
        assertEquals("101 was already handled", listOf(102L), second.second.map { it.updateId() })
    }

    @Test
    fun `an empty batch saves nothing`() = runBlocking {
        var saves = 0
        val (offset, fresh) = takeNewUpdates(100L, emptyList(), RecentUpdateIds(256)) { saves++ }
        assertEquals(100L, offset)
        assertTrue(fresh.isEmpty())
        assertEquals(0, saves)
    }
}
