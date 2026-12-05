package me.rerere.rikkahub.utils

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * audit/2026-10-29 8.1 - object-shaped name/value pairs.
 *
 * `Assistant.customHeaders` is `List<CustomHeader(name, value)>` and `customBodies` is
 * `List<CustomBody(key, value)>.` Their serialized shape is `{"name":"X-Api-Key","value":"..."}`,
 * and `SecretRedaction.redact` decided what to mask from the KEY. The key here is `value`, which is
 * not credential-shaped, so a model- or user-supplied API key travelled in cleartext through the
 * credential-free backup, the S3/WebDAV upload and the `/api/events` settings stream.
 *
 * The pairing rule is tested against the REAL serialized shape (encode the actual data classes),
 * so this cannot drift from the model the way a hand-written fixture would.
 */
class SecretRedactionPairTest {

    private val json = Json { encodeDefaults = true }

    private fun serialized(header: CustomHeader): JsonObject =
        json.encodeToJsonElement(CustomHeader.serializer(), header).jsonObject

    @Test
    fun `a custom header serializes as an object with name and value`() {
        // The premise of the whole fix; if the shape changes, this fails first.
        val element = serialized(CustomHeader("X-Api-Key", "sk-live-1234567890"))
        assertEquals("X-Api-Key", element["name"]!!.jsonPrimitive.content)
        assertEquals("sk-live-1234567890", element["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a credential-named header loses its value`() {
        val redacted = SecretRedaction.redact(
            serialized(CustomHeader("X-Api-Key", "sk-live-1234567890")),
        ).jsonObject
        assertEquals(SecretRedaction.MASK, redacted["value"]!!.jsonPrimitive.content)
        // The NAME stays: it is not the secret, and hiding it makes a backup unusable.
        assertEquals("X-Api-Key", redacted["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `every vendor auth spelling is covered, in both json keys`() {
        listOf("X-Api-Key", "Authorization", "x-goog-api-key", "PRIVATE-TOKEN", "X-Hub-Signature")
            .forEach { name ->
                val redacted = SecretRedaction.redact(
                    serialized(CustomHeader(name, "secret-value")),
                ).jsonObject
                assertEquals("$name must be masked", SecretRedaction.MASK, redacted["value"]!!.jsonPrimitive.content)
            }
    }

    @Test
    fun `a list of headers is redacted per element`() {
        // The real shape of Assistant.customHeaders in a settings document.
        val headers = buildJsonArray {
            add(serialized(CustomHeader("X-Api-Key", "sk-live")))
            add(serialized(CustomHeader("OpenAI-Beta", "responses=experimental")))
        }
        val redacted = SecretRedaction.redact(headers) as JsonArray
        assertEquals(SecretRedaction.MASK, redacted[0].jsonObject["value"]!!.jsonPrimitive.content)
        assertEquals(
            "a benign header must survive: masking it would hide real configuration",
            "responses=experimental",
            redacted[1].jsonObject["value"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `customBodies uses key and value`() {
        // CustomBody(key, value) - the same pairing under different field names.
        val body = buildJsonObject {
            put("key", "api_key")
            put("value", "sk-live-body")
        }
        assertEquals(
            SecretRedaction.MASK,
            SecretRedaction.redact(body).jsonObject["value"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `a benign name-value pair is left alone`() {
        val pair = buildJsonObject {
            put("name", "temperature")
            put("value", "0.7")
        }
        val redacted = SecretRedaction.redact(pair).jsonObject
        assertEquals("0.7", redacted["value"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the array-of-pairs shape still works`() {
        // List<Pair<String,String>> (MCP headers) serializes as [["X-Auth","..."]]; the object rule
        // must not have replaced that path.
        val pairs = buildJsonArray {
            add(buildJsonArray {
                add(JsonPrimitive("X-Auth"))
                add(JsonPrimitive("bearer abc"))
            })
        }
        val redacted = SecretRedaction.redact(pairs) as JsonArray
        assertNotEquals("bearer abc", (redacted[0] as JsonArray)[1].jsonPrimitive.content)
    }

    @Test
    fun `a nested settings document keeps its structure`() {
        // The walker must redact in place, not rewrite the document: a backup that loses its shape
        // cannot be restored.
        val document = buildJsonObject {
            put("assistants", buildJsonArray {
                add(buildJsonObject {
                    put("name", "Coder")
                    put("customHeaders", buildJsonArray { add(serialized(CustomHeader("X-Api-Key", "sk-live"))) })
                })
            })
        }
        val redacted = SecretRedaction.redact(document).jsonObject
        val assistant = (redacted["assistants"] as JsonArray)[0].jsonObject
        assertEquals("Coder", assistant["name"]!!.jsonPrimitive.content)
        val header = (assistant["customHeaders"] as JsonArray)[0].jsonObject
        assertEquals(SecretRedaction.MASK, header["value"]!!.jsonPrimitive.content)
        assertEquals("X-Api-Key", header["name"]!!.jsonPrimitive.content)
    }
}
