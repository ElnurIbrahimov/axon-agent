package me.rerere.rikkahub.utils

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hosted MCP servers put their credential in the URL (a long token in the path, or a key in the
 * query). Redaction matched key NAMES only, so `url` went out verbatim to the web settings stream
 * and into the "credential-free" backup that is uploaded to WebDAV/S3.
 */
class SecretRedactionUrlTest {

    @Test
    fun `a token in the path or a key in the query is a credential`() {
        assertTrue(SecretRedaction.urlCarriesCredential("https://mcp.zapier.com/api/mcp/s/ODQ2MmU3ZjUtNGRmZi00Yz/mcp"))
        assertTrue(SecretRedaction.urlCarriesCredential("https://mcp.example.com/sse?api_key=abc123"))
        assertTrue(SecretRedaction.urlCarriesCredential("https://mcp.example.com/sse?token=abc"))
    }

    @Test
    fun `a plain server address is not`() {
        assertFalse(SecretRedaction.urlCarriesCredential("http://192.168.1.5:8080/mcp"))
        assertFalse(SecretRedaction.urlCarriesCredential("https://mcp.example.com/sse"))
        assertFalse(SecretRedaction.urlCarriesCredential("https://docs.example.com/v1/streamable-http"))
    }

    private val settings = """
        {"mcpServers":[
          {"id":"m1","url":"https://mcp.zapier.com/api/mcp/s/ODQ2MmU3ZjUtNGRmZi00Yz/mcp"},
          {"id":"m2","url":"http://192.168.1.5:8080/mcp"}
        ]}
    """.trimIndent()

    @Test
    fun `settings redaction masks a credential-bearing MCP url and keeps a plain one`() {
        val out = SecretRedaction.redactSettings(Json.parseToJsonElement(settings))
        val servers = out.jsonObject["mcpServers"]!!.jsonArray.map { it.jsonObject }
        assertEquals(JsonPrimitive(SecretRedaction.MASK), servers[0]["url"])
        assertEquals(JsonPrimitive("http://192.168.1.5:8080/mcp"), servers[1]["url"])
    }

    @Test
    fun `restore puts a masked MCP url back from the live server with the same id`() {
        val live = Json.parseToJsonElement(settings)
        val exported = SecretRedaction.redactSettings(live)
        assertEquals(live, me.rerere.rikkahub.data.sync.mergeLiveCredentials(exported, live))
    }
}
