package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Fix round 1, m8: a photo sent to a video or image service (animate, edit) is scaled so its long
 * side is at most 2048 px, keeping its shape; a smaller photo keeps its size.
 */
class VendorPhotoSizeTest {

    @Test
    fun `a 12 MP camera photo comes down to a 2048 px long side`() {
        assertEquals(2048 to 1536, vendorPhotoSize(4000, 3000))
        assertEquals(1536 to 2048, vendorPhotoSize(3000, 4000))
        assertEquals(2048 to 1152, vendorPhotoSize(4080, 2295))
    }

    @Test
    fun `a photo already small enough keeps its size`() {
        assertEquals(1024 to 768, vendorPhotoSize(1024, 768))
        assertEquals(2048 to 2048, vendorPhotoSize(2048, 2048))
    }

    @Test
    fun `nothing is ever scaled to zero`() {
        assertEquals(2048 to 1, vendorPhotoSize(10_000, 2))
    }
}
