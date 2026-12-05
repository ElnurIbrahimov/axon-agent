package me.rerere.ai.util

import me.rerere.ai.agent.StreamRetryBudget
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A rate-limited retry waits as long as the server asked, read from its headers or body. */
class RetryAfterHintTest {

    @Test
    fun `retry-after seconds and retry-after-ms are read, ms first`() {
        assertEquals(5_000L, retryAfterHintMs(headersOf("Retry-After", "5"), null))
        assertEquals(1_500L, retryAfterHintMs(headersOf("retry-after-ms", "1500", "retry-after", "9"), null))
    }

    @Test
    fun `an http-date retry-after becomes the time left`() {
        val now = 1_700_000_000_000L
        val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }
            .format(Date(now + 7_000))
        assertEquals(7_000L, retryAfterHintMs(headersOf("retry-after", date), null, nowMs = now))
    }

    @Test
    fun `gemini's retryDelay in the error body is used`() {
        val body = """{"error":{"code":429,"message":"Resource exhausted","details":[""" +
            """{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"17s"}]}}"""
        val error = httpErrorFromResponse(429, body)
        assertEquals(17_000L, error.retryAfterMs)
        assertEquals(17_000L, StreamRetryBudget.retryAfterMillis(error))
    }

    @Test
    fun `the header wins over a number in the message, through a wrapper`() {
        val error = HttpException("retry after 9 seconds", 429).withRetryAfter(headersOf("retry-after", "2"), null)
        assertEquals(2_000L, StreamRetryBudget.retryAfterMillis(RuntimeException("wrapped", error)))
    }

    @Test
    fun `no usable hint leaves it unset`() {
        assertNull(retryAfterHintMs(headersOf("retry-after", "soon"), "{}"))
        assertNull(httpErrorFromResponse(500, "oops", headersOf("x-other", "1")).retryAfterMs)
    }
}
