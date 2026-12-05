package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A read kept the first 512 KiB of a page's HTML and then the first 24,000 characters of its text,
 * so a long page's table or answer in its back half never reached the extractor (370 of 499 pages
 * in the bench pool were cut). The same reader serves research and search_web.
 */
class ResearchPageReadTest {

    private fun serving(html: String) = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/html; charset=utf-8")
            .body(html.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .build()
    }.build()

    /** About 720 KB of HTML with the answer near the end, past the old 512 KiB cut. */
    private val longPage: String = run {
        val filler = (1..9_000).joinToString("") { "<p>Paragraph $it talks about gardening and seasonal routines in some detail.</p>" }
        val tail = (1..50).joinToString("") { "<p>Closing paragraph $it about the weather.</p>" }
        "<html><body><article>$filler<p>The home battery price fell to 152 dollars per kWh in 2024.</p>$tail</article></body></html>"
    }

    @Test
    fun `a long page keeps the answer in its back half`() = runBlocking {
        assertTrue("the answer sits past the old 512 KiB cut", longPage.indexOf("152 dollars") > 600 * 1024)

        val read = readViaHttp(
            serving(longPage),
            null,
            ResearchSource("a", "Battery survey", "https://example.org/survey", "example.org", forSubQuestion = "home battery price per kWh"),
        )

        assertNull(read.readError)
        val text = read.text.orEmpty()
        assertTrue("the answer in the back half is read", text.contains("152 dollars per kWh"))
        assertTrue(text.take(80), text.startsWith("Paragraph 1 talks"))
        assertTrue(text.length.toString(), text.length <= DeepResearchEngine.PER_SOURCE_CHARS + 40)
        assertTrue("a cut page still says so", text.endsWith("[source truncated]"))
    }

    @Test
    fun `search_web's read of a long page finds the part that matches the query`() = runBlocking {
        val client = serving(longPage)
        val item = JsonObject(
            mapOf("title" to JsonPrimitive("t"), "url" to JsonPrimitive("https://example.org/survey"), "text" to JsonPrimitive("caption")),
        )
        // The reader search_web is given in the app: an address in, the page text out.
        val out = withPagePassages(
            "home battery price per kWh",
            listOf(item),
            read = { url -> readViaHttp(client, null, ResearchSource("search", "", url, "")).takeIf { it.readError == null }?.text },
            timeoutMs = 60_000,
        )

        val passages = out.single()["passages"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(passages.joinToString(" | ").take(300), passages.any { "152 dollars per kWh" in it })
    }
}
