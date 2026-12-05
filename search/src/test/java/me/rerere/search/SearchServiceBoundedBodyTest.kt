package me.rerere.search

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchServiceBoundedBodyTest {

    private fun responseWithBody(content: String): Response {
        val request = Request.Builder().url("https://example.com/").build()
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(content.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build()
    }

    @Test
    fun `a body larger than the limit says so instead of coming back cut`() {
        val cap = 256 * 1024
        val huge = "a".repeat(cap * 2)

        val failure = runCatching { boundedBody(responseWithBody(huge), cap) }.exceptionOrNull()

        assertTrue("failure was $failure", failure is SearchRetryableException)
        assertEquals("response larger than 256 KB", failure!!.message)
    }

    @Test
    fun `a body exactly at the limit comes back whole`() {
        val cap = 256 * 1024
        val exact = "a".repeat(cap)

        assertEquals(exact, boundedBody(responseWithBody(exact), cap))
    }

    @Test
    fun `an html page or error body larger than the limit comes back cut`() {
        val cap = 256 * 1024
        val huge = "a".repeat(cap * 2)

        assertEquals(cap, boundedBody(responseWithBody(huge), cap, allowCut = true).length)
    }

    @Test
    fun `returns a small body intact`() {
        val small = "<html><body>hello</body></html>"

        val result = boundedBody(responseWithBody(small), 256 * 1024)

        assertEquals(small, result)
    }

    @Test
    fun `a windows-1251 page without a header charset decodes by its meta tag`() {
        val page = "<html><head><meta charset=\"windows-1251\"></head><body>Цена батареи</body></html>"
        val bytes = page.toByteArray(java.nio.charset.Charset.forName("windows-1251"))
        val request = Request.Builder().url("https://example.ru/").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody("text/html".toMediaType()))
            .build()

        assertTrue(boundedBody(response, 256 * 1024).contains("Цена батареи"))
    }

    @Test
    fun `a json reply quoting a page's meta charset still decodes as utf-8`() {
        // JSON is UTF-8; a scraped page's own meta tag inside the reply says nothing about the reply.
        val reply = "{\"html\":\"<meta charset='windows-1251'>\",\"text\":\"Цена батареи\"}"
        val request = Request.Builder().url("https://api.example.com/").build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(reply.toByteArray(Charsets.UTF_8).toResponseBody("application/json".toMediaType()))
            .build()

        assertEquals(reply, boundedBody(response, 512 * 1024))
    }
}
