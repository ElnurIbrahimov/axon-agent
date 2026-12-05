package me.rerere.ai.util

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * Fix round 2, N3: a photo with transparency is laid on white before it becomes a JPEG for a
 * service (JPEG has no alpha; a transparent area came out black).
 */
class FlattenOnWhiteTest {

    @Test
    fun `transparent pixels come out white, opaque ones unchanged, half-transparent ones blended`() {
        val pixels = intArrayOf(
            0x00000000,
            0xFF102030.toInt(),
            0x80000000.toInt(),
            0x80FF0000.toInt(),
        )
        flattenOnWhite(pixels)
        assertArrayEquals(
            intArrayOf(
                0xFFFFFFFF.toInt(),
                0xFF102030.toInt(),
                0xFF7F7F7F.toInt(),
                0xFFFF7F7F.toInt(),
            ),
            pixels,
        )
    }
}
