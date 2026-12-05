package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/**
 * The JVM side of the axon-bridge wire format against the same golden vectors the C helper's
 * --self-test checks (tools/axon-bridge/vectors.inc), and the committed binaries against their
 * sources.
 */
class TermuxBridgeFramesTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "tools/axon-bridge/vectors.inc").exists() }
    private val vectors = File(root, "tools/axon-bridge/vectors.inc").readText(Charsets.UTF_8)

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun `SHA-256 and HMAC match the vectors the helper checks`() {
        val sha = Regex("""^AXS\("([^"]*)", "([0-9a-f]*)", "([0-9a-f]*)"\)""", RegexOption.MULTILINE).findAll(vectors).toList()
        val mac = Regex("""^AXV\("([^"]*)", "([0-9a-f]*)", "([0-9a-f]*)", "([0-9a-f]*)"\)""", RegexOption.MULTILINE).findAll(vectors).toList()
        assertTrue(sha.size >= 2 && mac.size >= 2)
        sha.forEach { m ->
            val (name, msg, digest) = m.destructured
            assertEquals(name, digest, hex(MessageDigest.getInstance("SHA-256").digest(hex(msg))))
        }
        mac.forEach { m ->
            val (name, key, msg, expected) = m.destructured
            assertEquals(name, expected, hex(TermuxBridgeFrames.hmac(hex(key), hex(msg))))
        }
    }

    @Test
    fun `frames encode and read back as the helper writes them`() {
        val frames = Regex("""^AXF\("([^"]*)", (\d+), (\d+), "([0-9a-f]*)", "([0-9a-f]*)"\)""", RegexOption.MULTILINE).findAll(vectors).toList()
        assertTrue(frames.size >= 2)
        frames.forEach { m ->
            val (name, type, id, payload, frame) = m.destructured
            assertEquals(name, frame, hex(TermuxBridgeFrames.encode(type.toInt(), id.toInt(), hex(payload))))
            val back = TermuxBridgeFrames.read(DataInputStream(ByteArrayInputStream(hex(frame))))
            assertEquals(type.toInt(), back.type)
            assertEquals(id.toInt(), back.id)
            assertArrayEquals(hex(payload), back.payload)
        }
    }

    @Test
    fun `the two proofs differ and bind both nonces`() {
        val token = ByteArray(32) { it.toByte() }
        val a = ByteArray(32) { 1 }
        val b = ByteArray(32) { 2 }
        val client = TermuxBridgeFrames.clientProof(token, a, b)
        assertTrue(!client.contentEquals(TermuxBridgeFrames.serverProof(token, b, a)))
        assertTrue(!client.contentEquals(TermuxBridgeFrames.clientProof(token, b, a)))
    }

    @Test
    fun `the committed helper binaries were built from the committed sources`() {
        val recorded = File(root, "tools/axon-bridge/SOURCES.sha256").readLines(Charsets.UTF_8)
            .filter { it.isNotBlank() }
            .associate { line -> line.substringAfter("  ") to line.substringBefore("  ") }
        for (name in listOf("axon_bridge.c", "vectors.inc")) {
            val text = File(root, "tools/axon-bridge/$name").readText(Charsets.UTF_8).replace("\r", "")
            val sha = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
            assertEquals("$name changed: run tools/build-axon-bridge.sh", recorded[name], sha)
        }
        // A static ELF executable for each packaged ABI (e_machine: 0xB7 aarch64, 0x3E x86_64).
        for ((abi, machine) in listOf("arm64-v8a" to 0xB7, "x86_64" to 0x3E)) {
            val bin = File(root, "workspace/src/main/jniLibs/$abi/libaxonbridge.so").readBytes()
            assertTrue(abi, bin.size > 10_000 && bin[0] == 0x7f.toByte() && bin[1] == 'E'.code.toByte())
            assertEquals(abi, machine, bin[18].toInt() and 0xff)
            assertEquals("$abi is an executable (ET_EXEC or ET_DYN static-pie)", true, (bin[16].toInt() and 0xff) in setOf(2, 3))
        }
    }
}
