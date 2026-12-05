package me.rerere.ai.provider.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * 2026-10-22 ten-lens L02-8 - the HttpBodyLimit caps never see SSE bytes, so one hostile event
 * could be inflated into a String and a JsonElement tree on the OkHttp thread.
 */
class SseEventBoundTest {

    @Test
    fun `an event at the cap is accepted`() {
        val event = SseEvent(data = "x".repeat(1024))
        assertEquals(event, event.requireBounded(1024))
    }

    @Test
    fun `an event over the cap is rejected before parsing`() {
        val event = SseEvent(data = "x".repeat(1025))
        val failure = assertThrows(java.io.IOException::class.java) { event.requireBounded(1024) }
        assertEquals(true, failure.message.orEmpty().contains("exceeds"))
    }

    @Test
    fun `the default cap is generous enough for an inline image but finite`() {
        assertEquals(8 * 1024 * 1024, MAX_SSE_EVENT_CHARS)
    }
}
