package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** A photo still in the conversation is encoded once, not on every request of every step. */
class ImageEncodeCacheTest {

    @Test
    fun `an image is encoded once per file version`() {
        val file = java.io.File.createTempFile("img", ".jpg").apply {
            writeBytes(byteArrayOf(1, 2, 3))
            deleteOnExit()
        }
        var encodes = 0
        val encode = { encodes++; "b64" to "image/jpeg" }
        ImageEncodeCache.getOrPut(file, "image/jpeg", encode)
        assertEquals("b64" to "image/jpeg", ImageEncodeCache.getOrPut(file, "image/jpeg", encode))
        assertEquals(1, encodes)

        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        ImageEncodeCache.getOrPut(file, "image/jpeg", encode)
        assertEquals("a changed file is encoded again", 2, encodes)
    }
}
