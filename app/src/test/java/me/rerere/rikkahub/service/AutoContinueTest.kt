package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** E5 - a reply cut off by a dropped stream is picked up once on its own, never twice. */
class AutoContinueTest {

    private fun reply(text: String) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        stopReason = "failed",
    )

    @Test
    fun `a dropped stream continues a half-written reply once`() {
        val tried = mutableSetOf<kotlin.uuid.Uuid>()
        val half = reply("The first part of the answer")
        assertTrue(shouldAutoContinueAfterDrop(java.io.IOException("connection reset"), half, tried))
        assertFalse(shouldAutoContinueAfterDrop(java.io.IOException("connection reset"), half, tried))
    }

    @Test
    fun `nothing written yet, a cancel, or a user turn is left alone`() {
        val tried = mutableSetOf<kotlin.uuid.Uuid>()
        assertFalse(shouldAutoContinueAfterDrop(java.io.IOException("reset"), reply(""), tried))
        assertFalse(shouldAutoContinueAfterDrop(kotlinx.coroutines.CancellationException("stop"), reply("half"), tried))
        assertFalse(shouldAutoContinueAfterDrop(java.io.IOException("reset"), UIMessage.user("hi"), tried))
    }
}
