package me.rerere.rikkahub.replay

import android.content.res.AssetManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

private const val TAG = "ReplayServer"

/**
 * A loopback OpenAI-compatible endpoint that replays a recorded SSE transcript with its original
 * timing, so the frame benchmark streams the same reply every run. Benchmark build type only.
 *
 * Why a loopback server and not a provider class: the chat path builds its OkHttp request from
 * the provider's base URL, so `http://127.0.0.1:<PORT>/v1` needs no change in app code. The
 * private-address checks (ai/util/PrivateAddressGuard.kt, GuardedDns) guard URLs a provider's
 * response names and MCP/web tools, not the chat base URL (local servers like Ollama are
 * supported), and the network security config permits cleartext for user endpoints.
 *
 * Transcript format (assets/replay/<scenario>.sse): SSE exactly as the provider sent it, plus a
 * comment line `: +<ms>` before an event: the delay since the previous event. Comment lines are
 * not forwarded. The request's `model` picks the transcript: `replay-<scenario>`.
 */
internal object ReplayServer {
    const val PORT = 18765

    /** Every transcript in assets/replay; a request for anything else gets a 404. */
    val SCENARIOS = listOf("reasoning-list", "code-fence", "table")

    private var server: ServerSocket? = null

    @Synchronized
    fun start(assets: AssetManager) {
        if (server?.isClosed == false) return
        val socket = ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"))
        server = socket
        thread(name = "replay-accept", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    Log.w(TAG, "accept stopped", e)
                    break
                }
                thread(name = "replay-serve", isDaemon = true) { serve(assets, client) }
            }
        }
    }

    /**
     * Stops listening, so a `reset` leaves nothing bound to [PORT]; an exchange in flight ends on
     * its own. The next `seed` starts a new server.
     */
    @Synchronized
    fun stop() {
        val socket = server ?: return
        server = null
        try {
            socket.close()
        } catch (e: IOException) {
            Log.w(TAG, "closing the replay server failed", e)
        }
    }

    private fun serve(assets: AssetManager, client: Socket) {
        try {
            client.use { socket ->
                val input = socket.getInputStream()
                val head = readHead(input)
                val body = if (CHUNKED.containsMatchIn(head)) {
                    String(readChunked(input), Charsets.UTF_8)
                } else {
                    // A length too long for an Int is over the limit too, not "no body".
                    val length = CONTENT_LENGTH.find(head)?.groupValues?.get(1)
                        ?.let { it.toIntOrNull() ?: Int.MAX_VALUE } ?: 0
                    if (length > MAX_BODY_BYTES) throw IOException("request body of $length bytes is over the limit")
                    String(readExactly(input, length), Charsets.UTF_8)
                }
                val out = socket.getOutputStream()
                val requestLine = head.substringBefore("\r\n")
                if (!requestLine.startsWith("POST ") || "/chat/completions" !in requestLine) {
                    respond(out, 404, """{"error":{"message":"replay serves chat completions only"}}""")
                    return
                }
                val scenario = MODEL.find(body)?.groupValues?.get(1)?.removePrefix("replay-")
                if (scenario == null || scenario !in SCENARIOS) {
                    respond(out, 404, """{"error":{"message":"no replay transcript for model $scenario"}}""")
                    return
                }
                if (!STREAM.containsMatchIn(body)) {
                    // Titles, suggestions and other side calls ask without streaming.
                    respond(
                        out,
                        200,
                        """{"id":"replay","object":"chat.completion","model":"replay-$scenario",""" +
                            """"choices":[{"index":0,"message":{"role":"assistant","content":"Replay"},""" +
                            """"finish_reason":"stop"}]}""",
                    )
                    return
                }
                streamTranscript(assets, scenario, out)
            }
        } catch (e: Exception) {
            // The app cancelled the reply, the benchmark moved on, or the request was malformed:
            // this exchange is over. Caught broadly: an uncaught throw here would kill the app.
            Log.w(TAG, "exchange ended", e)
        }
    }

    private fun streamTranscript(assets: AssetManager, scenario: String, out: OutputStream) {
        out.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8),
        )
        out.flush()
        assets.open("replay/$scenario.sse").bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEach { line ->
                when {
                    line.startsWith(": +") -> line.removePrefix(": +").trim().toLongOrNull()
                        ?.takeIf { it > 0 }?.let { Thread.sleep(it) }
                    line.startsWith(":") -> Unit
                    else -> {
                        out.write((line + "\n").toByteArray(Charsets.UTF_8))
                        if (line.isEmpty()) out.flush()
                    }
                }
            }
        }
        out.flush()
    }

    private fun respond(out: OutputStream, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val reason = if (status == 200) "OK" else "Not Found"
        out.write(
            ("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8),
        )
        out.write(bytes)
        out.flush()
    }

    /** The request line and headers, up to the blank line. */
    private fun readHead(input: InputStream): String {
        val head = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0) throw IOException("connection closed inside the request head")
            head.write(b)
            matched = when {
                b == HEAD_END[matched].code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (head.size() > MAX_HEAD_BYTES) throw IOException("request head too large")
        }
        return head.toString(Charsets.UTF_8.name())
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bytes, read, length - read)
            if (n < 0) throw IOException("connection closed inside the request body")
            read += n
        }
        return bytes
    }

    /** A `Transfer-Encoding: chunked` body: hex size line, bytes, CRLF; a zero size ends it. */
    private fun readChunked(input: InputStream): ByteArray {
        val body = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input).substringBefore(';').trim().toInt(16)
            if (size < 0 || size > MAX_BODY_BYTES - body.size()) throw IOException("chunked request body is over the limit")
            if (size == 0) {
                readLine(input)
                return body.toByteArray()
            }
            body.write(readExactly(input, size))
            readLine(input)
        }
    }

    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) throw IOException("connection closed inside a chunked body")
            if (b == '\n'.code) return line.toString().trimEnd('\r')
            line.append(b.toChar())
            if (line.length > MAX_HEAD_BYTES) throw IOException("chunked body line too long")
        }
    }

    private const val HEAD_END = "\r\n\r\n"
    private const val MAX_HEAD_BYTES = 64 * 1024

    /**
     * The largest request body read. The app's chat requests (history plus every tool's schema)
     * are far smaller; without a bound a bogus Content-Length allocated that many bytes and could
     * take the app down with an OutOfMemoryError.
     */
    private const val MAX_BODY_BYTES = 16 * 1024 * 1024
    private val CONTENT_LENGTH = Regex("""(?im)^content-length:\s*(\d+)""")
    private val CHUNKED = Regex("""(?im)^transfer-encoding:\s*chunked""")
    private val MODEL = Regex(""""model"\s*:\s*"([^"]+)"""")
    private val STREAM = Regex(""""stream"\s*:\s*true""")
}
