package me.rerere.rikkahub.web

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The `/api/events` settings stream must never carry provider keys, passwords, or tokens.
 * These tests pin the redaction rules — including the negative case (`maxTokens` must NOT
 * be redacted) so a future broadened matcher can't silently break provider settings.
 */
class WebJsonRedactionTest {

    @Test
    fun `apiKey fields are redacted, including inside arrays of objects`() {
        val input = buildJsonObject {
            put("providers", buildJsonArray {
                add(buildJsonObject {
                    put("name", JsonPrimitive("OpenAI"))
                    put("apiKey", JsonPrimitive("sk-super-secret"))
                })
            })
        }

        val out = redactSecrets(input) as JsonObject
        val first = (out["providers"] as JsonArray)[0] as JsonObject
        assertEquals(JsonPrimitive("***"), first["apiKey"])
        assertEquals(JsonPrimitive("OpenAI"), first["name"])
    }

    @Test
    fun `password and token fields are redacted`() {
        val input = buildJsonObject {
            put("webServerAccessPassword", JsonPrimitive("hunter2"))
            put("telegramBotToken", JsonPrimitive("123456:ABC"))
            put("normalField", JsonPrimitive("keep me"))
        }

        val out = redactSecrets(input) as kotlinx.serialization.json.JsonObject
        assertEquals(JsonPrimitive("***"), out["webServerAccessPassword"])
        assertEquals(JsonPrimitive("***"), out["telegramBotToken"])
        assertEquals(JsonPrimitive("keep me"), out["normalField"])
    }

    @Test
    fun `maxTokens is preserved - the word-boundary guard`() {
        val input = buildJsonObject {
            put("maxTokens", JsonPrimitive("8192"))
            put("maxOutputTokens", JsonPrimitive("4096"))
        }

        val out = redactSecrets(input)
        // Neither contains a standalone `token` word; both must survive untouched.
        assertEquals(input, out)
    }

    @Test
    fun `private key PEM fields are redacted`() {
        val input = buildJsonObject {
            put("privateKey", JsonPrimitive("-----BEGIN PRIVATE KEY-----"))
            put("serviceAccountEmail", JsonPrimitive("svc@project.iam.gserviceaccount.com"))
        }

        val out = redactSecrets(input) as JsonObject
        assertEquals(JsonPrimitive("***"), out["privateKey"])
        // The email identifies, it does not authenticate - keep it readable.
        assertEquals(JsonPrimitive("svc@project.iam.gserviceaccount.com"), out["serviceAccountEmail"])
    }

    @Test
    fun `MCP header pairs are redacted by their name`() {
        // McpCommonOptions.headers is List<Pair<String, String>> - serialized as arrays.
        val input = buildJsonObject {
            put("headers", buildJsonArray {
                add(buildJsonArray { add(JsonPrimitive("Authorization")); add(JsonPrimitive("Bearer sk-123")) })
                add(buildJsonArray { add(JsonPrimitive("x-api-key")); add(JsonPrimitive("secret-key")) })
                add(buildJsonArray { add(JsonPrimitive("X-Trace")); add(JsonPrimitive("keep-me")) })
            })
        }

        val out = redactSecrets(input) as JsonObject
        val headers = out["headers"] as JsonArray
        assertEquals(JsonPrimitive("***"), (headers[0] as JsonArray)[1])
        assertEquals(JsonPrimitive("***"), (headers[1] as JsonArray)[1])
        assertEquals(JsonPrimitive("keep-me"), (headers[2] as JsonArray)[1])
        // Header NAMES stay readable.
        assertEquals(JsonPrimitive("Authorization"), (headers[0] as JsonArray)[0])
    }

    @Test
    fun `cookie values are redacted`() {
        val input = buildJsonObject { put("cookie", JsonPrimitive("session=abc")) }
        val out = redactSecrets(input) as JsonObject
        assertEquals(JsonPrimitive("***"), out["cookie"])
    }
}
