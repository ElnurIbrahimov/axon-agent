package me.rerere.rikkahub.service

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P9b - the ring is centred on the agent's tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FingerRingTest {

    @Test
    fun `the ring's corner sits half its size up and left of the tap`() {
        assertEquals(78 to 178, FingerRing.origin(100f, 200f, 44))
        assertEquals(-22 to -22, FingerRing.origin(0f, 0f, 44))
    }
}
