package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers web_fetch's input-validation paths, all of which early-return before any network
 * call — so a default [OkHttpClient] is never actually used. Real request/response behavior
 * is exercised by instrumented tests / live runs.
 */
class WebFetchToolTest {

    private val tool: Tool = webFetchTool(OkHttpClient())
    private val readonlyTool: Tool = webFetchTool(OkHttpClient(), allowWrite = false)

    private fun invoke(args: String): JsonObject = invokeWith(tool, args)

    private fun invokeWith(which: Tool, args: String): JsonObject {
        val text = runBlocking {
            (which.execute(Json.parseToJsonElement(args)) as List<*>)
                .filterIsInstance<UIMessagePart.Text>()
                .first().text
        }
        return Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.error() = this["error"]?.jsonPrimitive?.content

    @Test fun `missing url is rejected`() {
        assertEquals("missing_url", invoke("""{}""").error())
    }

    @Test fun `blank url is rejected`() {
        assertEquals("missing_url", invoke("""{"url":"   "}""").error())
    }

    @Test fun `non-http url is rejected`() {
        assertEquals("bad_url", invoke("""{"url":"ftp://example.com/x"}""").error())
    }

    @Test fun `file url is rejected`() {
        assertEquals("bad_url", invoke("""{"url":"file:///etc/passwd"}""").error())
    }

    @Test fun `unsupported method is rejected`() {
        assertEquals(
            "bad_method",
            invoke("""{"url":"https://example.com","method":"TRACE"}""").error(),
        )
    }

    @Test fun `post is blocked in unattended runs before any network call`() {
        val err = invokeWith(
            readonlyTool,
            """{"url":"https://example.com","method":"POST","body":"x"}""",
        ).error()
        assertEquals("write_blocked_unattended", err)
    }

    @Test fun `method is case-insensitive and clears validation`() {
        // "get" normalises to GET and clears the url/method validation gate. Loopback is now
        // refused up front by the egress guard's literal-IP pre-check, so the envelope reports
        // blocked_address instead of reaching the network layer.
        val err = invoke("""{"url":"http://127.0.0.1:9","method":"get"}""").error()
        assertEquals("blocked_address", err)
    }

    @Test fun `malformed url is rejected as bad_request`() {
        // Passes the http(s)-prefix check but is not a valid URL — caught at request build.
        assertEquals("bad_request", invoke("""{"url":"http://"}""").error())
    }

    @Test
    fun `default body cap is raised for extraction modes`() {
        // Raw HTML needs a small cap because it is mostly markup; extracted prose does not.
        assertTrue(WEB_FETCH_EXTRACT_CAP > WEB_FETCH_BODY_CAP)
        assertEquals(8 * 1024, WEB_FETCH_BODY_CAP)
    }

    @Test
    fun `parseExtractMode maps names and defaults to raw`() {
        assertEquals(FetchExtract.RAW, parseExtractMode(null))
        assertEquals(FetchExtract.RAW, parseExtractMode("raw"))
        assertEquals(FetchExtract.ARTICLE, parseExtractMode("article"))
        assertEquals(FetchExtract.TEXT, parseExtractMode("text"))
        assertEquals(FetchExtract.LINKS, parseExtractMode("links"))
        assertEquals(FetchExtract.METADATA, parseExtractMode("metadata"))
    }

    @Test
    fun `parseExtractMode rejects an unknown mode`() {
        assertEquals(null, parseExtractModeOrNull("nonsense"))
    }

    @Test
    fun `extract envelope carries pagination fields`() {
        val html = "<html><body><article><p>${"Prose sentence here. ".repeat(30)}</p></article></body></html>"

        val json = Json.parseToJsonElement(
            buildExtractEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/a",
                html = html,
                contentType = "text/html",
                mode = FetchExtract.ARTICLE,
                maxChars = 50,
                startIndex = 0,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject

        assertEquals(200, json["status"]!!.jsonPrimitive.content.toInt())
        assertEquals(true, json["truncated"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(50, json["next_start_index"]!!.jsonPrimitive.content.toInt())
        assertTrue(json["text"]!!.jsonPrimitive.content.contains("Prose sentence"))
    }

    @Test
    fun `empty extraction is reported as an error not a success`() {
        // The reference server returned status 200 with an empty body twice and the agent
        // never noticed. An empty extraction must be loud.
        val json = Json.parseToJsonElement(
            buildExtractEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/a",
                html = "<html><body></body></html>",
                contentType = "text/html",
                mode = FetchExtract.ARTICLE,
                maxChars = 5000,
                startIndex = 0,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject

        assertEquals("empty_extraction", json["error"]!!.jsonPrimitive.content)
        assertTrue(json["recovery"]!!.jsonPrimitive.content.contains("extract_mode"))
    }

    @Test
    fun `pdf envelope carries the document marker and text`() {
        val json = Json.parseToJsonElement(
            buildPdfEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/paper.pdf",
                mode = FetchExtract.ARTICLE,
                text = "---Page 1:\nAbstract: something.",
                maxChars = 32_768,
                startIndex = 0,
                bodyTruncated = false,
                headers = mapOf("content-type" to "application/pdf"),
            ),
        ).jsonObject
        assertEquals("pdf", json["document"]!!.jsonPrimitive.content)
        assertEquals("article", json["extract_mode"]!!.jsonPrimitive.content)
        assertEquals(true, json["text"]!!.jsonPrimitive.content.contains("Abstract"))
        assertEquals("https://example.com/paper.pdf", json["final_url"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pdf text honours max_chars and start_index like the html path`() {
        // Ten-lens 04-P2 - the PDF branch used to return the whole text regardless of the
        // window arguments; a long PDF was unpageable.
        val long = "abcdefghij".repeat(1_000) // 10 000 chars
        val first = Json.parseToJsonElement(
            buildPdfEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/paper.pdf",
                mode = FetchExtract.ARTICLE,
                text = long,
                maxChars = 4_000,
                startIndex = 0,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject
        assertEquals(4_000, first["text"]!!.jsonPrimitive.content.length)
        assertEquals("true", first["truncated"]!!.jsonPrimitive.content)
        assertEquals("4000", first["next_start_index"]!!.jsonPrimitive.content)

        val second = Json.parseToJsonElement(
            buildPdfEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/paper.pdf",
                mode = FetchExtract.ARTICLE,
                text = long,
                maxChars = 100_000,
                startIndex = 4_000,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject
        assertEquals(6_000, second["text"]!!.jsonPrimitive.content.length)
        assertEquals("false", second["truncated"]!!.jsonPrimitive.content)
        assertEquals(null, second["next_start_index"])
    }

    @Test
    fun `raw body honours max_chars and start_index like the other modes`() {
        // Raw mode returned the whole first 8 KB whatever max_chars and start_index said, and no
        // next_start_index, so the rest of a raw body could not be paged.
        val body = "0123456789".repeat(2_000) // 20 000 chars
        fun raw(maxChars: Int, startIndex: Int) = Json.parseToJsonElement(
            buildRawEnvelope(
                status = 200,
                ok = true,
                finalUrl = "https://example.com/data.json",
                body = body,
                maxChars = maxChars,
                startIndex = startIndex,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject

        val first = raw(maxChars = 1_000, startIndex = 0)
        assertEquals(1_000, first["body"]!!.jsonPrimitive.content.length)
        assertEquals("true", first["truncated"]!!.jsonPrimitive.content)
        assertEquals("1000", first["next_start_index"]!!.jsonPrimitive.content)

        val last = raw(maxChars = 8_192, startIndex = 15_000)
        assertEquals(5_000, last["body"]!!.jsonPrimitive.content.length)
        assertEquals("false", last["truncated"]!!.jsonPrimitive.content)
        assertNull(last["next_start_index"])
    }

    @Test
    fun `a raw read fetches enough of the body to reach the requested window`() {
        assertTrue(rawReadByteCap(startIndex = 20_000, maxChars = 8_192) >= 28_192)
        assertTrue(rawReadByteCap(startIndex = 0, maxChars = 8_192) >= WEB_FETCH_BODY_CAP)
    }

    @Test
    fun `scanned pdf reports empty_extraction with pdf-specific recovery`() {
        val json = Json.parseToJsonElement(
            buildPdfEmptyEnvelope(200, "https://example.com/scan.pdf"),
        ).jsonObject
        assertEquals("empty_extraction", json["error"]!!.jsonPrimitive.content)
        assertTrue(json["detail"]!!.jsonPrimitive.content.contains("PDF"))
    }

    @Test
    fun `headers are omitted unless requested`() {
        val html = "<html><body><article><p>${"Prose. ".repeat(60)}</p></article></body></html>"

        val without = Json.parseToJsonElement(
            buildExtractEnvelope(200, true, "https://e.com", html, "text/html", FetchExtract.ARTICLE, 5000, 0, false, null),
        ).jsonObject
        val with = Json.parseToJsonElement(
            buildExtractEnvelope(200, true, "https://e.com", html, "text/html", FetchExtract.ARTICLE, 5000, 0, false, mapOf("x-a" to "b")),
        ).jsonObject

        assertEquals(null, without["headers"])
        assertTrue(with["headers"]!!.jsonObject.containsKey("x-a"))
    }

    @Test
    fun `an http error body is a labelled hint, not article text`() {
        // deep-10 D6-01 - readability used to run over a 404 page and the result was returned
        // as `text` beside ok=false, so a model reading `text` quoted the error page.
        val body = "<html><body><h1>Not found</h1><p>${"x".repeat(900)}</p></body></html>"
        val json = Json.parseToJsonElement(
            buildExtractEnvelope(
                status = 404,
                ok = false,
                finalUrl = "https://example.com/missing",
                html = body,
                contentType = "text/html",
                mode = FetchExtract.ARTICLE,
                maxChars = 5000,
                startIndex = 0,
                bodyTruncated = false,
                headers = null,
            ),
        ).jsonObject

        assertEquals(false, json["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("http_error", json["error"]!!.jsonPrimitive.content)
        assertNull("an error page must not be presented as extracted text", json["text"])
        assertTrue(json["detail"]!!.jsonPrimitive.content.contains("404"))
        assertTrue(
            "the hint is capped, not the whole body",
            json["error_body_hint"]!!.jsonPrimitive.content.length <= 400,
        )
    }
}
