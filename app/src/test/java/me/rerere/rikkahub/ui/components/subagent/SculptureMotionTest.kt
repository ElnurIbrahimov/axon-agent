package me.rerere.rikkahub.ui.components.subagent

import me.rerere.rikkahub.ui.components.room.RingPresence
import org.junit.Assert.assertEquals
import org.junit.Test

/** How a sculpture moves for where its turn stands (rooms and teammates alike). */
class SculptureMotionTest {

    @Test
    fun `each presence has its motion`() {
        assertEquals(SculptureMotion.TURNING, sculptureMotion(RingPresence.THINKING))
        assertEquals(SculptureMotion.TURNING, sculptureMotion(RingPresence.WORKING))
        assertEquals("needs you: a pulse, then still", SculptureMotion.PULSE, sculptureMotion(RingPresence.NEEDS_YOU))
        assertEquals("done: eases back to rest", SculptureMotion.SETTLING, sculptureMotion(RingPresence.DONE))
        assertEquals("passed: still, and the ring dims it", SculptureMotion.DIMMED, sculptureMotion(RingPresence.PASSED))
        assertEquals(SculptureMotion.STILL, sculptureMotion(RingPresence.FAILED))
        assertEquals(SculptureMotion.REST, sculptureMotion(RingPresence.IDLE))
        assertEquals(SculptureMotion.REST, sculptureMotion(RingPresence.QUEUED))
        assertEquals(SculptureMotion.REST, sculptureMotion(RingPresence.RAISED_HAND))
    }

    @Test
    fun `the turn is slow at rest and quick while working`() {
        assertEquals(0.25f, sculptureTurnSpeed(working = 0f, done = 0f, turning = true), 1e-6f)
        assertEquals(1.35f, sculptureTurnSpeed(working = 1f, done = 0f, turning = false), 1e-6f)
    }

    @Test
    fun `a turn at rest is paced at about 24 frames a second`() {
        // Settled at rest (idle, or fully done): wait out the rest of 41 ms since the last frame.
        assertEquals(36L, sculptureFrameWaitMs(pulsing = false, working = 0f, needs = 0f, done = 0f, sinceLastMs = 5L))
        assertEquals(41L, sculptureFrameWaitMs(pulsing = false, working = 0f, needs = 0f, done = 1f, sinceLastMs = 0L))
        // Already late: no wait.
        assertEquals(0L, sculptureFrameWaitMs(pulsing = false, working = 0f, needs = 0f, done = 0f, sinceLastMs = 60L))
    }

    @Test
    fun `work, a needs-you pulse and any easing keep the full frame rate`() {
        assertEquals(0L, sculptureFrameWaitMs(pulsing = false, working = 1f, needs = 0f, done = 0f, sinceLastMs = 5L))
        assertEquals("work fading out", 0L, sculptureFrameWaitMs(pulsing = false, working = 0.4f, needs = 0f, done = 0.6f, sinceLastMs = 5L))
        assertEquals(0L, sculptureFrameWaitMs(pulsing = true, working = 0f, needs = 1f, done = 0f, sinceLastMs = 5L))
        assertEquals("done easing in", 0L, sculptureFrameWaitMs(pulsing = false, working = 0f, needs = 0f, done = 0.5f, sinceLastMs = 5L))
        assertEquals("needs-you easing out", 0L, sculptureFrameWaitMs(pulsing = false, working = 0f, needs = 0.5f, done = 0f, sinceLastMs = 5L))
    }

    @Test
    fun `done slows a still face nearly to a stop, but a face that turns on screen back to its slow turn`() {
        // A teammate that finished with the panel closed: the last of its turn slows right down.
        assertEquals(0.05f, sculptureTurnSpeed(working = 0f, done = 1f, turning = false), 1e-6f)
        // A room member that finished, its strip on screen: back to the idle turn, not a near stop.
        assertEquals(0.25f, sculptureTurnSpeed(working = 0f, done = 1f, turning = true), 1e-6f)
    }
}
