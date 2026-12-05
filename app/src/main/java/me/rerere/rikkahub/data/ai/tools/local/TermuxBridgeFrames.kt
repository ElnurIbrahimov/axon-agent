package me.rerere.rikkahub.data.ai.tools.local

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The wire format axon-bridge (tools/axon-bridge/axon_bridge.c) speaks: `u32 length | u8 type |
 * u32 id | payload`, big-endian, where length counts type, id and payload. Golden vectors in
 * tools/axon-bridge/vectors.inc keep this side and the C side in step.
 */
internal object TermuxBridgeFrames {
    const val PROTO = 1

    const val HELLO = 1
    const val AUTH = 2
    const val AUTH_OK = 3
    const val PING = 4
    const val PONG = 5
    const val EXEC = 10
    const val STARTED = 11
    const val OUT = 12
    const val ERR = 13
    const val EXIT = 14
    const val SIGNAL = 15
    const val DETACH = 16
    const val DETACHED = 17
    const val ERROR = 18

    const val MAX_PAYLOAD = 1 shl 20

    class Frame(val type: Int, val id: Int, val payload: ByteArray)

    fun encode(type: Int, id: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(9 + payload.size)
            .putInt(5 + payload.size)
            .put(type.toByte())
            .putInt(id)
            .put(payload)
            .array()

    /** The next frame on [input]; throws on a closed stream or a length the helper never sends. */
    fun read(input: DataInputStream): Frame {
        val length = input.readInt()
        if (length < 5 || length > MAX_PAYLOAD + 5) throw IOException("bad frame length $length")
        val type = input.readUnsignedByte()
        val id = input.readInt()
        val payload = ByteArray(length - 5)
        input.readFully(payload)
        return Frame(type, id, payload)
    }

    /** `u32 count`, then each string as `u32 length | UTF-8 bytes` (no NULs: the helper refuses them). */
    fun strings(values: List<String>): ByteArray {
        val parts = values.map { it.toByteArray(Charsets.UTF_8) }
        require(parts.none { bytes -> bytes.any { it == 0.toByte() } }) { "NUL in an EXEC string" }
        val buf = ByteBuffer.allocate(4 + parts.sumOf { 4 + it.size })
        buf.putInt(parts.size)
        parts.forEach { buf.putInt(it.size).put(it) }
        return buf.array()
    }

    fun u32(payload: ByteArray): Int = ByteBuffer.wrap(payload, 0, 4).int

    fun hmac(key: ByteArray, message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(message)

    /** What the client sends to prove it holds the token: bound to both sides' nonces. */
    fun clientProof(token: ByteArray, helperNonce: ByteArray, clientNonce: ByteArray): ByteArray =
        hmac(token, "AXB1C".toByteArray(Charsets.US_ASCII) + helperNonce + clientNonce)

    /** What the helper must answer, so Axon never sends a command to whatever else took the port. */
    fun serverProof(token: ByteArray, clientNonce: ByteArray, helperNonce: ByteArray): ByteArray =
        hmac(token, "AXB1S".toByteArray(Charsets.US_ASCII) + clientNonce + helperNonce)

    /** The helper's greeting: protocol version, its nonce, and `axon-bridge <proto> <sha256 of itself>`. */
    class Hello(val version: Int, val nonce: ByteArray, val build: String) {
        val binarySha: String get() = build.substringAfterLast(' ')
    }

    fun parseHello(frame: Frame): Hello? {
        if (frame.type != HELLO || frame.payload.size < 33) return null
        return Hello(
            version = frame.payload[0].toInt() and 0xff,
            nonce = frame.payload.copyOfRange(1, 33),
            build = String(frame.payload, 33, frame.payload.size - 33, Charsets.US_ASCII),
        )
    }
}
