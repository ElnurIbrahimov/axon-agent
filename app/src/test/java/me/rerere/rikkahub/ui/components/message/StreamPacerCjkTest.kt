package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.service.chat.titleFailureCoolsDown
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.cancellation.CancellationException

/** Chinese and Japanese replies stream evenly, like replies with spaces between words. */
class StreamPacerCjkTest {

    private val chinese = "这是一个很长的中文回答，用来检查文字是否会一点一点地出现，而不是一下子全部显示出来。".repeat(4)

    @Test
    fun `a chinese burst is spread over many frames, a character at a time`() {
        val pacer = StreamPacer()
        // 100 ms of frames at 120 Hz.
        for (i in 0..12) pacer.frame(chinese, streaming = true, nowMs = i * 1000L / 120)
        assertTrue("revealed ${pacer.revealed} of ${chinese.length}", pacer.revealed in 1..chinese.length / 4)
    }

    @Test
    fun `a title request cancelled by the next message does not hold titles back`() {
        assertFalse(titleFailureCoolsDown(CancellationException("next message")))
        assertTrue(titleFailureCoolsDown(IllegalStateException("429")))
    }
}
