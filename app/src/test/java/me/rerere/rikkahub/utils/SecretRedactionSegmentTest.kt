package me.rerere.rikkahub.utils

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security round pins: the segment matcher (ported from McpHeaderRedactor) must catch
 * vendor-named auth headers - X-Auth / X-Key / X-Hub-Signature / PRIVATE-TOKEN - in the
 * shared redactor the backup walker and the /api/events stream both consult, while benign
 * keys (maxTokens, content-type, access-control-request-headers) stay visible.
 */
class SecretRedactionSegmentTest {

    @Test
    fun `vendor auth header names are sensitive`() {
        assertTrue(SecretRedaction.isSensitiveKey("X-Auth"))
        assertTrue(SecretRedaction.isSensitiveKey("x-key"))
        assertTrue(SecretRedaction.isSensitiveKey("X-Hub-Signature"))
        assertTrue(SecretRedaction.isSensitiveKey("PRIVATE-TOKEN"))
        assertTrue(SecretRedaction.isSensitiveKey("x-goog-api-key"))
        assertTrue(SecretRedaction.isSensitiveKey("Proxy-Authorization"))
    }

    @Test
    fun `benign hyphenated and camel keys stay visible`() {
        assertFalse(SecretRedaction.isSensitiveKey("maxTokens"))
        assertFalse(SecretRedaction.isSensitiveKey("maxOutputTokens"))
        assertFalse(SecretRedaction.isSensitiveKey("content-type"))
        assertFalse(SecretRedaction.isSensitiveKey("access-control-request-headers"))
        assertFalse(SecretRedaction.isSensitiveKey("page-size"))
    }

    @Test
    fun `bare structural keys are not segment-matched`() {
        // {"auth": {...}} / {"key": ...} are structure, not credentials - a segment match
        // here would mask their entire subtree (regression guard for RequestLogMaskingTest).
        assertFalse(SecretRedaction.isSensitiveKey("auth"))
        assertFalse(SecretRedaction.isSensitiveKey("key"))
        assertFalse(SecretRedaction.isSensitiveKey("signature"))
    }

    @Test
    fun `header pair arrays are redacted by the segment matcher`() {
        val input = buildJsonObject {
            put("headers", buildJsonArray {
                add(buildJsonArray { add(JsonPrimitive("X-Auth")); add(JsonPrimitive("tok-123")) })
                add(buildJsonArray { add(JsonPrimitive("X-Key")); add(JsonPrimitive("k-456")) })
                add(buildJsonArray { add(JsonPrimitive("X-Hub-Signature")); add(JsonPrimitive("sig-789")) })
                add(buildJsonArray { add(JsonPrimitive("Content-Type")); add(JsonPrimitive("application/json")) })
            })
        }

        val out = SecretRedaction.redact(input) as JsonObject
        val headers = out["headers"] as JsonArray
        assertEquals(JsonPrimitive("***"), (headers[0] as JsonArray)[1])
        assertEquals(JsonPrimitive("***"), (headers[1] as JsonArray)[1])
        assertEquals(JsonPrimitive("***"), (headers[2] as JsonArray)[1])
        assertEquals(JsonPrimitive("application/json"), (headers[3] as JsonArray)[1])
    }

    @Test
    fun `access-key-shaped names are masked too`() {
        // S3-style access key IDs are credential identifiers; the shareable
        // settings.json must not carry them.
        assertTrue(SecretRedaction.isSensitiveKey("accessKeyId"))
        assertTrue(SecretRedaction.isSensitiveKey("access_key_id"))
        val input = buildJsonObject {
            put("s3", buildJsonObject { put("accessKeyId", JsonPrimitive("AKIAEXAMPLE123")) })
        }
        val out = SecretRedaction.redact(input) as JsonObject
        assertEquals(JsonPrimitive("***"), (out["s3"] as JsonObject)["accessKeyId"])
    }

    @Test
    fun `plain keys inside objects still recurse and survive`() {
        val input = buildJsonObject {
            put("server", buildJsonObject {
                put("url", JsonPrimitive("https://example.test"))
                put("X-Auth", JsonPrimitive("tok-999"))
            })
        }
        val out = SecretRedaction.redact(input) as JsonObject
        val server = out["server"] as JsonObject
        assertEquals(JsonPrimitive("https://example.test"), server["url"])
        assertEquals(JsonPrimitive("***"), server["X-Auth"])
    }

    @Test
    fun `pricing per-token fields are rates, not credentials`() {
        // deep-10 follow-up: the backup walker masked price*PerToken to ***; restore merged
        // it to "" and Settings decoding failed on the empty string (instrumented sweep).
        assertFalse(SecretRedaction.isSensitiveKey("pricePromptPerToken"))
        assertFalse(SecretRedaction.isSensitiveKey("priceCompletionPerToken"))
        assertFalse(SecretRedaction.isSensitiveKey("priceCachedPromptPerToken"))
        // real credential names keep matching.
        assertTrue(SecretRedaction.isSensitiveKey("accessToken"))
        assertTrue(SecretRedaction.isSensitiveKey("refresh_token"))
        assertTrue(SecretRedaction.isSensitiveKey("token"))
    }

    @Test
    fun `token counts and limits are not credentials`() {
        // A custom body {"key":"max_tokens"} was masked as a credential, restored as "***",
        // and every request to that provider failed on a string where a number belongs.
        assertFalse(SecretRedaction.isSensitiveKey("max_tokens"))
        assertFalse(SecretRedaction.isSensitiveKey("max_completion_tokens"))
        assertFalse(SecretRedaction.isSensitiveKey("thinking_token_budget"))
        assertFalse(SecretRedaction.isSensitiveKey("token_limit"))
        // credential spellings keep matching, including plural ones.
        assertTrue(SecretRedaction.isSensitiveKey("bot_token"))
        assertTrue(SecretRedaction.isSensitiveKey("access_token"))
        assertTrue(SecretRedaction.isSensitiveKey("refresh_tokens"))
        assertTrue(SecretRedaction.isSensitiveKey("api_key_tokens"))
    }

    @Test
    fun `a name-value object is a credential pair only when the name is header-shaped`() {
        val header = SecretRedaction.redact(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"X-Api-Key","value":"sk-1"}"""),
        ) as JsonObject
        assertEquals(JsonPrimitive("***"), header["value"])

        // An injection titled "Secret persona" is prose, not a header; its content is not a key.
        val injection = SecretRedaction.redact(
            kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"Secret persona","content":"Answer tersely."}"""),
        ) as JsonObject
        assertEquals(JsonPrimitive("Answer tersely."), injection["content"])
    }
}
