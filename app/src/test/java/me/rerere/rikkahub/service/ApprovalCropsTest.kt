package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/** U2 - the approval picture is cut around the spot and stays on the screen. */
class ApprovalCropsTest {

    @Test
    fun `the crop centres on the point and stays on the screen`() {
        assertEquals(CropBox(300, 1050, 480, 300), cropBox(1080, 2400, 540, 1200, 40))
        val corner = cropBox(1080, 2400, 10, 2390, 40)
        assertEquals(0, corner.left)
        assertEquals(2400 - 300, corner.top)
        val big = cropBox(1080, 2400, 540, 1200, 200)
        assertEquals(CropBox(0, 800, 1080, 800), big)
        assertEquals(CropBox(0, 0, 200, 100), cropBox(200, 100, 50, 50, 40))
    }

    @Test
    fun `a tool call id becomes a safe file name`() {
        assertEquals("call____x.jpg", ApprovalCrops.nameFor("call/../x"))
        assertEquals("toolu_01AbC-9.jpg", ApprovalCrops.nameFor("toolu_01AbC-9"))
    }
}
