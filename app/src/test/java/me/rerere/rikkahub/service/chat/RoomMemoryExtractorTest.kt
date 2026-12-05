package me.rerere.rikkahub.service.chat

import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B3: a room's facts about the owner fed only the host, and only when the host itself had memory on. */
class RoomMemoryExtractorTest {

    private val host = Assistant(name = "Axon", enableMemory = false, useGlobalMemory = false)
    private val rex = Assistant(name = "Rex", enableMemory = true)
    private val juno = Assistant(name = "Juno", enableMemory = false)

    @Test
    fun `facts go to the shared pool when any member keeps memories`() {
        val extractor = roomMemoryExtractor(host, listOf(host, rex, juno), roomMemory = null)
        assertTrue(extractor.enableMemory)
        assertTrue("every member reads the shared pool in a room", extractor.useGlobalMemory)
        assertEquals(host.id, extractor.id)
    }

    @Test
    fun `the room's own memory switch decides for everyone`() {
        assertFalse(roomMemoryExtractor(host, listOf(host, rex), roomMemory = false).enableMemory)
        assertTrue(roomMemoryExtractor(host, listOf(host, juno), roomMemory = true).enableMemory)
    }

    @Test
    fun `nobody with memory on writes nothing`() {
        assertFalse(roomMemoryExtractor(host, listOf(host, juno), roomMemory = null).enableMemory)
    }
}
