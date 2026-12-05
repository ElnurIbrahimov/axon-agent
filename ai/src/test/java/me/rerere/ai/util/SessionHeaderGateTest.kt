package me.rerere.ai.util

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * deep-10 02-F6 - the conversation id header is emitted ONLY for the endpoint that
 * documents a session header; every other OpenAI-compatible / Claude / Google endpoint
 * must not learn the conversation identifier.
 */
class SessionHeaderGateTest {

    @Test
    fun `session headers are limited to the documented host`() {
        val opencode = Request.Builder().url("https://opencode.ai/v1/chat/completions")
            .configureSessionHeaders("https://opencode.ai/v1/chat/completions", "conv-1")
            .build()
        assertEquals("conv-1", opencode.header("X-Session-ID"))
        assertEquals("conv-1", opencode.header("x-opencode-session"))

        val other = Request.Builder().url("https://api.example.com/v1/chat/completions")
            .configureSessionHeaders("https://api.example.com/v1/chat/completions", "conv-1")
            .build()
        assertNull(other.header("X-Session-ID"))
        assertNull(other.header("x-opencode-session"))

        val noSession = Request.Builder().url("https://opencode.ai/x")
            .configureSessionHeaders("https://opencode.ai/x", null)
            .build()
        assertNull(noSession.header("X-Session-ID"))
    }
}
