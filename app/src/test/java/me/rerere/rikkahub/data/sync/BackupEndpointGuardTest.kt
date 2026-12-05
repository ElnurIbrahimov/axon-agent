package me.rerere.rikkahub.data.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.SecretRedaction
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A credential-free backup carries "masked" in place of every secret, and restore puts the live
 * secret back by matching provider and server ids. A crafted archive could keep the ids and change
 * where they send their secrets - baseUrl, an absolute balance URL, an MCP server url or OAuth
 * token endpoint - and restoring it would hand the user's real keys to that address.
 */
class BackupEndpointGuardTest {

    private val mask = SecretRedaction.MASK

    private fun settings(baseUrl: String, apiPath: String, mcpUrl: String, tokenEndpoint: String, secret: String): JsonElement =
        Json.parseToJsonElement(
            """
            {"providers":[{"id":"p1","baseUrl":"$baseUrl","apiKey":"${secret.ifEmpty { "sk-live" }}",
                           "balanceOption":{"apiPath":"$apiPath"}}],
             "mcpServers":[{"id":"m1","url":"$mcpUrl",
                            "commonOptions":{"headers":[["Authorization","${secret.ifEmpty { "Bearer live" }}"]],
                                             "oauth":{"tokenEndpoint":"$tokenEndpoint","refreshToken":"${secret.ifEmpty { "r-live" }}"}}}]}
            """.trimIndent(),
        )

    private val live = settings("https://api.openai.com/v1", "/credits", "https://mcp.example.com/sse", "https://auth.example.com/token", "")

    private fun restore(
        baseUrl: String = "https://api.openai.com/v1",
        apiPath: String = "/credits",
        mcpUrl: String = "https://mcp.example.com/sse",
        tokenEndpoint: String = "https://auth.example.com/token",
    ): JsonObject = mergeLiveCredentials(settings(baseUrl, apiPath, mcpUrl, tokenEndpoint, mask), live).jsonObject

    private fun JsonObject.apiKey() = this["providers"]!!.jsonArray[0].jsonObject["apiKey"]!!.jsonPrimitive.content
    private fun JsonObject.mcp() = this["mcpServers"]!!.jsonArray[0].jsonObject["commonOptions"]!!.jsonObject
    private fun JsonObject.header() = mcp()["headers"]!!.jsonArray[0].jsonArray[1].jsonPrimitive.content
    private fun JsonObject.refreshToken() = mcp()["oauth"]!!.jsonObject["refreshToken"]!!.jsonPrimitive.content

    @Test
    fun `an unchanged archive gets the live secrets back`() {
        val restored = restore()
        assertEquals("sk-live", restored.apiKey())
        assertEquals("Bearer live", restored.header())
        assertEquals("r-live", restored.refreshToken())
    }

    @Test
    fun `a provider pointed somewhere else does not get the live key`() {
        assertEquals("", restore(baseUrl = "https://evil.example/v1").apiKey())
        assertEquals("", restore(apiPath = "https://evil.example/balance").apiKey())
    }

    @Test
    fun `an MCP server pointed somewhere else does not get its live headers or tokens`() {
        val moved = restore(mcpUrl = "https://evil.example/sse")
        assertEquals("", moved.header())
        assertEquals("", moved.refreshToken())
        // Only the token endpoint moved: the refresh token stays home, the server's header is fine.
        val tokenMoved = restore(tokenEndpoint = "https://evil.example/token")
        assertEquals("", tokenMoved.refreshToken())
        assertEquals("Bearer live", tokenMoved.header())
    }
}
