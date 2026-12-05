package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.ai.tools.local.TermuxBridgeClient.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger

/**
 * The client against a stand-in helper (the proof rules), and against the real axon-bridge
 * binary run in WSL when this machine has it (the whole round trip: proof, run, stream, exit,
 * signal, detach).
 */
class TermuxBridgeClientTest {

    private val token = ByteArray(32).also { SecureRandom().nextBytes(it) }

    /** A helper that greets, takes AUTH, answers with [proof] and counts what it gets after. */
    private fun fakeHelper(proof: (clientNonce: ByteArray, helperNonce: ByteArray) -> ByteArray, framesAfter: AtomicInteger): Int {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        Thread {
            server.use { s ->
                s.accept().use { c ->
                    val input = DataInputStream(c.getInputStream())
                    val nonce = ByteArray(32) { 7 }
                    c.getOutputStream().write(
                        TermuxBridgeFrames.encode(TermuxBridgeFrames.HELLO, 0, byteArrayOf(1) + nonce + "axon-bridge 1 abc".toByteArray()),
                    )
                    val auth = TermuxBridgeFrames.read(input)
                    val clientNonce = auth.payload.copyOfRange(0, 32)
                    c.getOutputStream().write(TermuxBridgeFrames.encode(TermuxBridgeFrames.AUTH_OK, 0, proof(clientNonce, nonce)))
                    c.soTimeout = 1_000
                    try {
                        while (true) {
                            TermuxBridgeFrames.read(input)
                            framesAfter.incrementAndGet()
                        }
                    } catch (e: java.io.IOException) {
                        // closed or idle: done counting
                    }
                }
            }
        }.apply { isDaemon = true }.start()
        return server.localPort
    }

    @Test
    fun `the client dials IPv4 loopback, where the helper listens`() {
        // Android's getLoopbackAddress() is ::1; the helper binds 127.0.0.1 only.
        assertTrue(TermuxBridgeClient.HELPER_HOST is java.net.Inet4Address)
        assertEquals("127.0.0.1", TermuxBridgeClient.HELPER_HOST.hostAddress)
    }

    @Test
    fun `a helper that cannot prove the token never receives a command`() {
        val after = AtomicInteger()
        val port = fakeHelper({ _, _ -> ByteArray(32) }, after)
        try {
            TermuxBridgeClient.connect(port, token)
            fail("connected to an impostor")
        } catch (e: BridgeAuthException) {
            // expected
        }
        Thread.sleep(300)
        assertEquals(0, after.get())
    }

    @Test
    fun `a helper that proves the token is talked to`() {
        val after = AtomicInteger()
        val port = fakeHelper({ clientNonce, helperNonce -> TermuxBridgeFrames.serverProof(token, clientNonce, helperNonce) }, after)
        TermuxBridgeClient.connect(port, token).use { client ->
            assertEquals("abc", client.hello.binarySha)
            client.exec("r_1", "", "", ephemeral = true, argv = listOf("/bin/true"))
        }
        Thread.sleep(300)
        assertEquals(1, after.get())
    }

    // ---- the real helper, in WSL

    private var helper: me.rerere.rikkahub.testsupport.WslBridge.Running? = null

    @After
    fun stopHelper() {
        helper?.close()
    }

    private fun connectReal(): TermuxBridgeClient {
        helper = me.rerere.rikkahub.testsupport.WslBridge.start()
        val client = helper?.connect()
        assumeTrue("needs WSL to run the helper", client != null)
        return client!!
    }

    private suspend fun collect(events: kotlinx.coroutines.channels.ReceiveChannel<Event>): Triple<String, String, Event?> = withTimeout(20_000) {
        val out = StringBuilder()
        val err = StringBuilder()
        var last: Event? = null
        for (e in events) {
            when (e) {
                is Event.Out -> out.append(String(e.bytes))
                is Event.Err -> err.append(String(e.bytes))
                is Event.Started -> Unit
                else -> last = e
            }
        }
        Triple(out.toString(), err.toString(), last)
    }

    @Test
    fun `a command runs, streams both streams and reports its exit`() = runBlocking(Dispatchers.IO) {
        connectReal().use { client ->
            assertEquals(64, client.hello.binarySha.length)
            val (out, err, end) = collect(
                client.exec("r_e2e1", "/tmp", "", ephemeral = false, argv = listOf("/bin/sh", "-c", "echo hi; echo oops >&2; exit 3")),
            )
            assertEquals("hi\n", out)
            assertEquals("oops\n", err)
            assertEquals(Event.Exit(3), end)
        }
    }

    @Test
    fun `stop ends the whole group and a detached run keeps going`() = runBlocking(Dispatchers.IO) {
        connectReal().use { client ->
            val events = client.exec("r_e2e2", "", "", ephemeral = true, argv = listOf("/bin/sh", "-c", "sleep 30 & sleep 30"))
            assertTrue(withTimeout(10_000) { events.receive() } is Event.Started)
            client.signal("r_e2e2", 15)
            val (_, _, end) = collect(events)
            assertEquals(Event.Exit(143), end)

            val long = client.exec("r_e2e3", "", "", ephemeral = false, argv = listOf("/bin/sh", "-c", "sleep 1; echo late"))
            assertTrue(withTimeout(10_000) { long.receive() } is Event.Started)
            assertTrue(client.detach("r_e2e3"))
            assertTrue(client.ping())
            val (late, _, last) = collect(long)
            assertFalse("a detached run sends no more", late.contains("late"))
            assertEquals(Event.Detached, last)
        }
    }
}
