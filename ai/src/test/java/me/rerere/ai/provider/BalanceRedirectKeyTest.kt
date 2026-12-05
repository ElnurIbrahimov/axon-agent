package me.rerere.ai.provider

import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Balance checks send the provider key in a header and used the plain client, which follows
 * redirects. OkHttp drops only `Authorization` when a redirect changes host, so Claude's
 * `x-api-key` and Google's `x-goog-api-key` went to whatever host the balance URL redirected
 * to. The model-list calls already use the credential-safe redirect loop.
 */
class BalanceRedirectKeyTest {

    /** Serves every connection with [response]; records each request's header lines. */
    private class Server(private val response: (Int) -> String) : AutoCloseable {
        val socket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val requests: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    client.use {
                        val reader = it.getInputStream().bufferedReader()
                        val lines = mutableListOf<String>()
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) {
                            lines += line
                            line = reader.readLine()
                        }
                        requests += lines
                        it.getOutputStream().write(response(socket.localPort).toByteArray())
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private fun check(fetch: suspend (baseUrl: String) -> String, keyHeader: String) {
        Server { _ ->
            val body = """{"balance":5}"""
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        }.use { other ->
            // Same machine, different host name: a different origin as far as redirects go.
            Server { _ ->
                "HTTP/1.1 302 Found\r\nLocation: http://localhost:${other.socket.localPort}/balance\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
            }.use { provider ->
                val balance = runBlocking { fetch("http://127.0.0.1:${provider.socket.localPort}") }
                assertEquals("5.00", balance)
                val headers = other.requests.single().map { it.substringBefore(':').lowercase() }
                assertTrue("$keyHeader reached the other host: $headers", keyHeader !in headers)
            }
        }
    }

    private val balance = BalanceOption(enabled = true, apiPath = "/balance", resultPath = "balance")

    @Test
    fun `claude balance does not send the key to another host`() = check(
        { base -> ClaudeProvider(OkHttpClient()).getBalance(ProviderSetting.Claude(apiKey = "sk-claude", baseUrl = base, balanceOption = balance)) },
        "x-api-key",
    )

    @Test
    fun `google balance does not send the key to another host`() = check(
        { base -> GoogleProvider(OkHttpClient()).getBalance(ProviderSetting.Google(apiKey = "g-key", baseUrl = base, balanceOption = balance)) },
        "x-goog-api-key",
    )

    @Test
    fun `openai balance does not send the key to another host`() = check(
        { base -> OpenAIProvider(OkHttpClient()).getBalance(ProviderSetting.OpenAI(apiKey = "sk-openai", baseUrl = base, balanceOption = balance)) },
        "authorization",
    )
}
