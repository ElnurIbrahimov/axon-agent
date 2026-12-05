package me.rerere.search

import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.zip.GZIPOutputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DuckDuckGo and Bing (the keyless search arms) set Accept-Encoding by hand. OkHttp only
 * unzips a response it asked for itself, so both read the gzip bytes as text, parsed no
 * results, and every keyless search came back empty from 2026-10-18 on.
 */
class SerpGzipTest {

    private val page = "<html><body><a class=\"result\">Baku</a></body></html>"
    private var seenEncoding: String? = null

    /** Stands in for the search site on localhost: always answers gzip-compressed, as both sites do. */
    private fun bodyOf(request: Request): String {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            seenEncoding = exchange.requestHeaders.getFirst("Accept-Encoding")
            val zipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(page.toByteArray()) } }.toByteArray()
            exchange.responseHeaders.add("Content-Encoding", "gzip")
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, zipped.size.toLong())
            exchange.responseBody.use { it.write(zipped) }
        }
        server.start()
        try {
            val local = request.url.newBuilder().scheme("http").host("127.0.0.1").port(server.address.port).build()
            return OkHttpClient().newCall(request.newBuilder().url(local).build()).execute().use { it.body.string() }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `the DuckDuckGo page arrives readable`() {
        val body = bodyOf(DuckDuckGoSearchService.serpRequest("https://html.duckduckgo.com/html/?q=baku", "en-US,en"))
        assertTrue(body, body.startsWith("<html"))
        assertEquals("gzip", seenEncoding)
    }

    @Test
    fun `the Bing page arrives readable`() {
        val body = bodyOf(BingSearchService.bingRequest("https://www.bing.com/search?q=baku", "en-US,en"))
        assertTrue(body, body.startsWith("<html"))
        assertEquals("gzip", seenEncoding)
    }
}
