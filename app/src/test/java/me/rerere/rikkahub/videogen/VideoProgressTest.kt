package me.rerere.rikkahub.videogen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Live Updates round - the video progress percent mapping for the in-progress
 * notification: provider values clamp into 0..100, unknown stays indeterminate.
 */
class VideoProgressTest {

    @Test
    fun `null progress renders indeterminate`() {
        assertNull(clampedVideoPercent(null))
    }

    @Test
    fun `in-range progress passes through`() {
        assertEquals(0, clampedVideoPercent(0))
        assertEquals(42, clampedVideoPercent(42))
        assertEquals(100, clampedVideoPercent(100))
    }

    @Test
    fun `out-of-range progress clamps`() {
        assertEquals(100, clampedVideoPercent(150))
        assertEquals(0, clampedVideoPercent(-7))
    }
}
