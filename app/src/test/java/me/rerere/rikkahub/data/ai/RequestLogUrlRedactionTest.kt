package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** deep-10 02-F2/06-F7/F13 - request-log ring URL + signature masking. */
class RequestLogUrlRedactionTest {

    @Test
    fun `credential query params are masked, others survive`() {
        val url = "https://aiplatform.googleapis.com/v1/x:generateContent?key=SECRET123&alt=json"
        val masked = redactUrlForLog(url)
        assertFalse(masked.contains("SECRET123"))
        assertTrue(masked.contains("key=██"))
        assertTrue(masked.contains("alt=json"))
    }

    @Test
    fun `urls without a query are unchanged`() {
        val url = "https://api.example.com/v1/chat"
        assertEquals(url, redactUrlForLog(url))
    }

    @Test
    fun `api_key and access_token variants are masked`() {
        val masked = redactUrlForLog("https://x/y?api_key=abc123&access_token=val9&model=m1")
        assertFalse(masked.contains("abc123"))
        assertFalse(masked.contains("val9"))
        assertTrue(masked.contains("api_key=██"))
        assertTrue(masked.contains("access_token=██"))
        assertTrue(masked.contains("model=m1"))
    }

    @Test
    fun `signature-shaped headers are masked like the shared redactors`() {
        assertTrue(isSensitiveHeaderName("X-Hub-Signature"))
        assertTrue(isSensitiveHeaderName("x-signature"))
        // Regression guard: content headers stay visible.
        assertFalse(isSensitiveHeaderName("Content-Type"))
    }

    @Test
    fun `signed-url and oauth params are masked too (ten-lens L04-1)`() {
        val masked = redactUrlForLog(
            "https://h/p?X-Amz-Signature=deadbeef&X-Amz-Credential=AKIA1234&sig=sigval" +
                "&refresh_token=rtok&client_secret=csec&jwt=jwtx&assertion=asrt&apikey=apk1&alt=json",
        )
        for (leaked in listOf("deadbeef", "AKIA1234", "sigval", "rtok", "csec", "jwtx", "asrt", "apk1")) {
            assertFalse(masked.contains(leaked))
        }
        assertTrue(masked.contains("X-Amz-Signature=██"))
        assertTrue(masked.contains("alt=json"))
    }
}
