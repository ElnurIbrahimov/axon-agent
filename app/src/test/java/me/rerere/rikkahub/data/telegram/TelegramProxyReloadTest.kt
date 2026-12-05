package me.rerere.rikkahub.data.telegram

import android.app.Application
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The bot's HTTP clients took the proxy once, when the app process created them, and lived for
 * the whole process: a proxy changed in the settings was ignored until the app was killed. They
 * are now rebuilt with the current proxy whenever the bot starts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramProxyReloadTest {

    /** A stand-in proxy: records the first line of each connection, then hangs up. */
    private class RecordingProxy(val name: String, private val seen: MutableList<String>) {
        val socket = ServerSocket(0)
        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val conn = runCatching { socket.accept() }.getOrNull() ?: break
                    conn.use { it.getInputStream().bufferedReader().readLine()?.let { line -> seen += "$name $line" } }
                }
            }
        }
        val port get() = socket.localPort
    }

    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val first = RecordingProxy("first", seen)
    private val second = RecordingProxy("second", seen)

    @After
    fun tearDown() {
        first.socket.close()
        second.socket.close()
    }

    private fun proxied(port: Int) = TelegramBotConfig(proxyEnabled = true, proxyType = "HTTP", proxyHost = "127.0.0.1", proxyPort = port)

    @Test
    fun `a proxy changed while the bot was stopped applies when it starts again`() = runBlocking {
        var config = proxied(first.port)
        val client = TelegramBotClient(tokenProvider = { "123:abc" }, proxyConfigProvider = { config })

        runCatching { client.getMe() }
        config = proxied(second.port)
        client.reloadProxy()
        runCatching { client.getMe() }

        assertEquals(
            listOf("first CONNECT api.telegram.org:443 HTTP/1.1", "second CONNECT api.telegram.org:443 HTTP/1.1"),
            seen.distinct(),
        )
    }
}
