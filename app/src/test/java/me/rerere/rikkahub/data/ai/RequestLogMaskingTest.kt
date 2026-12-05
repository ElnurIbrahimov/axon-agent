package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4.3 pins: the request-log ring is viewable and EXPORTABLE from Settings, so it is
 * treated as leaving the device — authorization-shaped headers and credential-shaped body
 * values must never land in it verbatim.
 */
class RequestLogMaskingTest {

    @Test
    fun `credential headers are masked by name`() {
        assertTrue(isSensitiveHeaderName("Authorization"))
        assertTrue(isSensitiveHeaderName("proxy-authorization"))
        assertTrue(isSensitiveHeaderName("X-Api-Key"))
        assertTrue(isSensitiveHeaderName("x-goog-api-key"))
        assertTrue(isSensitiveHeaderName("Cookie"))
        assertTrue(isSensitiveHeaderName("X-Custom-Token"))
    }

    @Test
    fun `content headers are not masked`() {
        assertFalse(isSensitiveHeaderName("Accept"))
        assertFalse(isSensitiveHeaderName("Content-Type"))
        assertFalse(isSensitiveHeaderName("User-Agent"))
        assertFalse(isSensitiveHeaderName("Accept-Encoding"))
    }

    @Test
    fun `json body values under credential keys are masked`() {
        val body = """{"model":"gpt-x","api_key":"sk-live-secret","messages":[{"content":"hi"}]}"""
        val redacted = redactRequestBodyForLog(body)!!
        assertTrue(redacted.contains("\"api_key\":\"***\""))
        assertTrue(redacted.contains("\"model\":\"gpt-x\""))
        assertFalse(redacted.contains("sk-live-secret"))
    }

    @Test
    fun `nested credential values are masked too`() {
        val body = """{"auth":{"refresh_token":"tok-123"},"name":"n"}"""
        val redacted = redactRequestBodyForLog(body)!!
        assertFalse(redacted.contains("tok-123"))
        assertTrue(redacted.contains("\"refresh_token\":\"***\""))
    }

    @Test
    fun `non-json bodies pass through untouched when the content type is unknown`() {
        val body = "grant_type=client_credentials&secret=abc"
        assertEquals(body, redactRequestBodyForLog(body))
    }

    @Test
    fun `form-urlencoded bodies mask credential values when the content type is known`() {
        // Security round - OAuth token exchanges post client_secret / refresh_token (and
        // the code) as form bodies; the JSON-only masker used to pass those verbatim.
        val body = "grant_type=refresh_token&refresh_token=tok-123&client_secret=sec-9&client_id=public"
        val redacted = redactRequestBodyForLog(body, "application/x-www-form-urlencoded")!!
        assertFalse(redacted.contains("tok-123"))
        assertFalse(redacted.contains("sec-9"))
        assertTrue(redacted.contains("refresh_token=***"))
        assertTrue(redacted.contains("client_secret=***"))
        assertTrue(redacted.contains("client_id=public"))
        assertTrue(redacted.contains("grant_type=refresh_token"))
    }

    @Test
    fun `a form code parameter is masked too`() {
        val body = "grant_type=authorization_code&code=abc123&client_id=public"
        val redacted = redactRequestBodyForLog(body, "application/x-www-form-urlencoded")!!
        assertFalse(redacted.contains("abc123"))
        assertTrue(redacted.contains("code=***"))
    }

    @Test
    fun `null and blank bodies are preserved`() {
        assertNull(redactRequestBodyForLog(null))
        assertEquals("", redactRequestBodyForLog(""))
        assertEquals("  ", redactRequestBodyForLog("  "))
    }
}
