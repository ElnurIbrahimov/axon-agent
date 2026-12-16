package me.rerere.rikkahub.testsupport

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * A plain HTTP/1.1 server on 127.0.0.1 for tests that need the real client stack (redirects,
 * DNS, the egress guard's network interceptor), where an interceptor stub would prove nothing.
 * [answer] gets each request's path and the server's port and returns the whole raw response.
 */
internal class LoopbackHttpServer(private val answer: (path: String, port: Int) -> String) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = socket.localPort

    /** The paths requested, in order. */
    val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())

    init {
        Thread {
            while (!socket.isClosed) {
                val connection = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                Thread { serve(connection) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun serve(connection: Socket) = connection.use {
        try {
            val reader = connection.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return@use
            while (reader.readLine()?.isNotEmpty() == true) Unit
            val path = requestLine.split(' ').getOrNull(1).orEmpty()
            paths += path
            connection.getOutputStream().apply {
                write(answer(path, port).toByteArray())
                flush()
            }
        } catch (e: IOException) {
            // The client went away (a refused hop closes the connection before it asks).
            paths += "closed: ${e.message}"
        }
    }

    override fun close() = socket.close()

    companion object {
        fun redirect(location: String) = "HTTP/1.1 302 Found\r\nLocation: $location\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"

        fun ok(body: String, type: String = "text/plain") =
            "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
    }
}
