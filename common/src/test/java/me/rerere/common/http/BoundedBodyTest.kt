package me.rerere.common.http

import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A capped download reads at most the cap, even when the body does not say its length. */
class BoundedBodyTest {

    private fun unknownLength(bytes: ByteArray) =
        Buffer().write(bytes).asResponseBody(contentType = null, contentLength = -1L)

    @Test
    fun `an unknown-length body within the cap is read whole`() {
        val bytes = ByteArray(1_000) { it.toByte() }
        assertArrayEquals(bytes, unknownLength(bytes).bytesWithin(1_000))
    }

    @Test
    fun `an unknown-length body one byte over the cap is refused`() {
        assertNull(unknownLength(ByteArray(1_001)).bytesWithin(1_000))
    }

    @Test
    fun `a body that never ends is refused after reading about the cap`() {
        var read = 0L
        val endless = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                val n = minOf(byteCount, 8_192L)
                sink.write(ByteArray(n.toInt()))
                read += n
                return n
            }
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
        }
        val body = endless.buffer().asResponseBody(contentType = null, contentLength = -1L)

        assertNull(body.bytesWithin(100_000))
        assertTrue("read $read bytes for a 100000-byte cap", read < 100_000 + 2 * 8_192)
    }
}
