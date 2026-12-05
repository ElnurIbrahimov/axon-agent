package me.rerere.ai.util

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The retry classifier in GenerationLoop distinguishes deterministic 4xx (don't retry) from
 * transient failures via `HttpException.statusCode`. These tests pin the plumbing that makes
 * that possible: a status code passed at the call site must survive the recursive descent
 * through nested error bodies.
 */
class ErrorParserStatusTest {

    @Test
    fun `status code threads through nested error objects`() {
        val el = Json.parseToJsonElement("""{"error":{"message":"invalid api key"}}""")
        val e = el.parseErrorDetail(401)
        assertEquals("invalid api key", e.message)
        assertEquals(401, e.statusCode)
    }

    @Test
    fun `status code threads through arrays`() {
        val el = Json.parseToJsonElement("""[{"detail":"rate limited"}]""")
        val e = el.parseErrorDetail(429)
        assertEquals("rate limited", e.message)
        assertEquals(429, e.statusCode)
    }

    @Test
    fun `status code is attached to a serialized catch-all object`() {
        val el = Json.parseToJsonElement("""{"unexpected":"shape"}""")
        val e = el.parseErrorDetail(400)
        assertEquals(400, e.statusCode)
    }

    @Test
    fun `omitting the status keeps the legacy null behaviour`() {
        val el = Json.parseToJsonElement("\"plain error\"")
        val e = el.parseErrorDetail()
        assertEquals("plain error", e.message)
        assertNull(e.statusCode)
    }

    @Test
    fun `embedded numeric code is picked up when no status is passed`() {
        val el = Json.parseToJsonElement("""{"error":{"code":429,"message":"quota"}}""")
        val e = el.parseErrorDetail()
        assertEquals("quota", e.message)
        assertEquals(429, e.statusCode)
    }

    @Test
    fun `explicit status wins over an embedded code`() {
        val el = Json.parseToJsonElement("""{"error":{"code":400,"message":"bad"}}""")
        val e = el.parseErrorDetail(500)
        assertEquals(500, e.statusCode)
    }

    @Test
    fun `non-HTTP and non-numeric embedded codes are ignored`() {
        val grpc = Json.parseToJsonElement("""{"error":{"code":6,"message":"not found"}}""").parseErrorDetail()
        assertNull(grpc.statusCode)
        val named = Json.parseToJsonElement("""{"error":{"code":"rate_limit_exceeded"}}""").parseErrorDetail()
        assertNull(named.statusCode)
    }
}
