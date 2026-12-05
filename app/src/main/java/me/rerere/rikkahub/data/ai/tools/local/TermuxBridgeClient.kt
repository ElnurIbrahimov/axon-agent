package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.ai.tools.local.TermuxBridgeFrames.AUTH
import me.rerere.rikkahub.data.ai.tools.local.TermuxBridgeFrames.AUTH_OK
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** The helper did not prove it holds the token: nothing was sent to it. */
internal class BridgeAuthException(message: String) : IOException(message)

/** The connection dropped while a call was waiting on it. */
internal class BridgeLostException : IOException("bridge_lost")

/**
 * One authenticated connection to axon-bridge. Calls are multiplexed by frame id: each gets a
 * channel of [Event]s that ends with its last event, or is closed with [BridgeLostException] when
 * the connection drops. A single reader thread owns the socket's input.
 */
internal class TermuxBridgeClient private constructor(
    private val socket: Socket,
    val hello: TermuxBridgeFrames.Hello,
) : Closeable {

    sealed interface Event {
        data class Started(val pid: Int) : Event
        class Out(val bytes: ByteArray) : Event
        class Err(val bytes: ByteArray) : Event
        data class Exit(val code: Int) : Event
        data class Error(val message: String) : Event
        data object Detached : Event
        data object Pong : Event
    }

    private val output = BufferedOutputStream(socket.getOutputStream())
    private val ids = AtomicInteger(1)
    private val calls = ConcurrentHashMap<Int, Channel<Event>>()

    /** Run id -> the EXEC call streaming it, so a detach can end that call's channel. */
    private val runs = ConcurrentHashMap<String, Int>()

    @Volatile
    var isOpen: Boolean = true
        private set

    init {
        Thread({ readLoop() }, "axon-bridge-reader").apply { isDaemon = true }.start()
    }

    private fun readLoop() {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        try {
            while (true) {
                val f = TermuxBridgeFrames.read(input)
                val event = when (f.type) {
                    TermuxBridgeFrames.STARTED -> Event.Started(TermuxBridgeFrames.u32(f.payload))
                    TermuxBridgeFrames.OUT -> Event.Out(f.payload)
                    TermuxBridgeFrames.ERR -> Event.Err(f.payload)
                    TermuxBridgeFrames.EXIT -> Event.Exit(TermuxBridgeFrames.u32(f.payload))
                    TermuxBridgeFrames.DETACHED -> Event.Detached
                    TermuxBridgeFrames.PONG -> Event.Pong
                    TermuxBridgeFrames.ERROR -> Event.Error(String(f.payload, Charsets.UTF_8))
                    else -> continue
                }
                val channel = calls[f.id] ?: continue
                channel.trySend(event)
                if (event !is Event.Out && event !is Event.Err && event !is Event.Started) {
                    calls.remove(f.id)
                    runs.values.remove(f.id)
                    channel.close()
                }
            }
        } catch (e: IOException) {
            android.util.Log.i(TAG, "bridge closed: ${e.message}")
        } finally {
            isOpen = false
            // Remove one by one: a channel registered while this runs is either closed here or
            // sees isOpen false and closes itself (see register).
            for (id in calls.keys.toList()) calls.remove(id)?.close(BridgeLostException())
            closeQuietly()
        }
    }

    private fun send(type: Int, id: Int, payload: ByteArray) {
        synchronized(output) {
            output.write(TermuxBridgeFrames.encode(type, id, payload))
            output.flush()
        }
    }

    /** A channel for call [id]; throws when the connection is already gone (nothing sent). */
    private fun register(id: Int): Channel<Event> {
        val channel = Channel<Event>(Channel.UNLIMITED)
        calls[id] = channel
        if (!isOpen) {
            calls.remove(id)
            throw IOException("bridge closed")
        }
        return channel
    }

    private fun open(type: Int, payload: ByteArray): ReceiveChannel<Event> {
        val id = ids.getAndIncrement()
        val channel = register(id)
        try {
            send(type, id, payload)
        } catch (e: IOException) {
            calls.remove(id)
            isOpen = false
            throw e
        }
        return channel
    }

    /**
     * Start [argv] as run [runId] in [workDir]. Throws when the request could not be sent, so the
     * caller knows nothing ran. [onDone] runs (with `$ec`) if the run ends detached; [ephemeral]
     * leaves no run folder behind once the end was delivered.
     */
    fun exec(runId: String, workDir: String, onDone: String, ephemeral: Boolean, argv: List<String>): ReceiveChannel<Event> {
        val payload = TermuxBridgeFrames.strings(listOf(runId, workDir, onDone, if (ephemeral) "e" else "") + argv)
        // The helper drops a connection that sends more: refuse here, before anything is sent.
        if (payload.size > TermuxBridgeFrames.MAX_PAYLOAD) throw IOException("command too large for the bridge")
        val id = ids.getAndIncrement()
        val channel = register(id)
        runs[runId] = id
        try {
            send(TermuxBridgeFrames.EXEC, id, payload)
        } catch (e: IOException) {
            calls.remove(id)
            runs.remove(runId)
            isOpen = false
            throw e
        }
        return channel
    }

    /** Signal the run's whole process group (TERM, INT or KILL). Best effort. */
    fun signal(runId: String, signal: Int) {
        try {
            send(TermuxBridgeFrames.SIGNAL, ids.getAndIncrement(), byteArrayOf(signal.toByte()) + runId.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            android.util.Log.w(TAG, "signal $signal to $runId not sent", e)
        }
    }

    /**
     * Stop streaming [runId]; it keeps running. True once the helper confirmed; the run's own
     * channel then ends with [Event.Detached] after whatever output was still on its way.
     */
    suspend fun detach(runId: String, timeoutMs: Long = 3_000): Boolean {
        val channel = try {
            open(TermuxBridgeFrames.DETACH, runId.toByteArray(Charsets.UTF_8))
        } catch (e: IOException) {
            return false
        }
        val ok = withTimeoutOrNull(timeoutMs) { channel.receiveCatching().getOrNull() } == Event.Detached
        if (ok) {
            runs.remove(runId)?.let { id ->
                calls.remove(id)?.let { run ->
                    run.trySend(Event.Detached)
                    run.close()
                }
            }
        }
        return ok
    }

    suspend fun ping(timeoutMs: Long = 2_000): Boolean {
        val channel = try {
            open(TermuxBridgeFrames.PING, ByteArray(0))
        } catch (e: IOException) {
            return false
        }
        return withTimeoutOrNull(timeoutMs) { channel.receiveCatching().getOrNull() } == Event.Pong
    }

    private fun closeQuietly() {
        try {
            socket.close()
        } catch (e: IOException) {
            android.util.Log.w(TAG, "close", e)
        }
    }

    override fun close() {
        isOpen = false
        closeQuietly()
    }

    companion object {
        private const val TAG = "AxonBridge"

        /**
         * IPv4 127.0.0.1, where the helper listens. Not getLoopbackAddress(): on Android that is
         * IPv6 ::1, so every connect was refused on the phone while every desktop test passed.
         */
        val HELPER_HOST: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /**
         * Connect to the helper on [port] and run the mutual proof. Throws [BridgeAuthException]
         * when the other side does not prove it holds [token]; no command is ever sent then.
         */
        fun connect(port: Int, token: ByteArray, timeoutMs: Int = 2_000): TermuxBridgeClient {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(HELPER_HOST, port), timeoutMs)
                socket.soTimeout = timeoutMs
                // Unbuffered: nothing past the handshake may be read here; the reader takes over.
                val input = DataInputStream(socket.getInputStream())
                val hello = TermuxBridgeFrames.parseHello(TermuxBridgeFrames.read(input))
                    ?: throw BridgeAuthException("no greeting")
                if (hello.version != TermuxBridgeFrames.PROTO) throw BridgeAuthException("protocol ${hello.version}")
                val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val out = socket.getOutputStream()
                out.write(TermuxBridgeFrames.encode(AUTH, 0, nonce + TermuxBridgeFrames.clientProof(token, hello.nonce, nonce)))
                out.flush()
                val answer = TermuxBridgeFrames.read(input)
                if (answer.type != AUTH_OK ||
                    !MessageDigest.isEqual(answer.payload, TermuxBridgeFrames.serverProof(token, nonce, hello.nonce))
                ) {
                    throw BridgeAuthException("the helper failed its proof")
                }
                socket.soTimeout = 0
                return TermuxBridgeClient(socket, hello)
            } catch (e: Exception) {
                socket.close()
                throw e
            }
        }
    }
}
