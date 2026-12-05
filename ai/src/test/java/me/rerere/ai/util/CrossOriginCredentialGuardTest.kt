package me.rerere.ai.util

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * OkHttp drops only `Authorization` on a cross-host redirect. A provider whose key rides in
 * `x-api-key` / `x-goog-api-key` handed it to whatever host its baseUrl redirected to.
 */
class CrossOriginCredentialGuardTest {

    /** One-connection-at-a-time HTTP/1.1 server; records each request's headers by lower-case name. */
    private class TinyServer(private val respond: (path: String) -> String) : AutoCloseable {
        val socket = ServerSocket(0)
        val requests = CopyOnWriteArrayList<Map<String, String>>()
        val port get() = socket.localPort
        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val conn = runCatching { socket.accept() }.getOrNull() ?: break
                conn.use { c ->
                    val reader = c.getInputStream().bufferedReader()
                    val path = reader.readLine()?.split(' ')?.getOrNull(1) ?: return@use
                    val headers = generateSequence { reader.readLine()?.takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                    requests += headers
                    c.getOutputStream().write(respond(path).toByteArray())
                    c.getOutputStream().flush()
                }
            }
        }

        override fun close() {
            socket.close()
            worker.join(1_000)
        }
    }

    private val servers = mutableListOf<TinyServer>()

    @After
    fun tearDown() = servers.forEach { it.close() }

    private fun server(respond: (String) -> String) = TinyServer(respond).also { servers += it }

    private fun ok() = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"

    private fun redirect(to: String) = "HTTP/1.1 302 Found\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

    private val client = OkHttpClient.Builder().addNetworkInterceptor(CrossOriginCredentialGuard).build()

    private fun call(url: String) = client.newCall(
        Request.Builder().url(url)
            .header("x-api-key", "sk-ant-secret")
            .header("x-goog-api-key", "goog-secret")
            .header("Accept", "application/json")
            .build(),
    ).execute().use { it.code }

    @Test
    fun `a redirect to another host loses every credential header`() {
        val target = server { ok() }
        // localhost and 127.0.0.1 are different hosts to OkHttp, so this is a cross-origin hop.
        val origin = server { redirect("http://127.0.0.1:${target.port}/v1/models") }

        assertEquals(200, call("http://localhost:${origin.port}/v1/models"))

        assertEquals("sk-ant-secret", origin.requests.single()["x-api-key"])
        val hop = target.requests.single()
        assertNull(hop["x-api-key"])
        assertNull(hop["x-goog-api-key"])
        assertEquals("application/json", hop["accept"])
    }

    @Test
    fun `a same-origin redirect keeps the key`() {
        lateinit var self: TinyServer
        self = server { path -> if (path == "/old") redirect("http://localhost:${self.port}/new") else ok() }

        assertEquals(200, call("http://localhost:${self.port}/old"))

        assertEquals(listOf("sk-ant-secret", "sk-ant-secret"), self.requests.map { it["x-api-key"] })
    }
}
