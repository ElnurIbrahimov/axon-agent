package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * dig 02 #8/#14 - the pure classifiers behind the tool-errors stop kind and the retry
 * classification stamped on tool_failed envelopes.
 */
class ToolTraceClassificationTest {

    private fun text(t: String) = listOf(UIMessagePart.Text(t))

    @Test
    fun `error envelopes are detected, ordinary results are not`() {
        assertTrue(toolOutputIsError(text("""{"error":"tool_failed","detail":"boom"}""")))
        assertTrue(toolOutputIsError(text("""{"error":"loop_detected"}""")))
        assertFalse(toolOutputIsError(text("""{"status":"ok","items":[]}""")))
        assertFalse(toolOutputIsError(text("just a plain text result")))
        assertFalse(toolOutputIsError(emptyList()))
    }

    @Test
    fun `transient failures are retryable, permanent ones are not`() {
        assertTrue(isRetryableToolFailure(java.io.IOException("connection reset")))
        assertTrue(isRetryableToolFailure(java.net.SocketTimeoutException("timeout")))
        assertTrue(isRetryableToolFailure(java.util.concurrent.TimeoutException("envelope expired")))
        // Wrapped transient failure (the common shape: runCatching inside a lambda).
        assertTrue(isRetryableToolFailure(RuntimeException("call failed", java.net.UnknownHostException("dns"))))
        // Permanent shapes.
        assertFalse(isRetryableToolFailure(IllegalArgumentException("bad args")))
        assertFalse(isRetryableToolFailure(SecurityException("blocked")))
    }

    @Test
    fun `cause chains cannot loop forever`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        // Self-referential cause (pathological) must terminate.
        val self = object : RuntimeException("self") {
            override val cause: Throwable get() = this
        }
        assertFalse(isRetryableToolFailure(self))
        assertFalse(isRetryableToolFailure(b))
    }
}
